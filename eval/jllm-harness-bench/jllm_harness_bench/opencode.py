"""opencode (public coding agent) as the agent of a harness-bench task, in the same container and with the same prompt,
workspace, limits and upstream grader as the jllm run (so the two results compare directly).

The binary is downloaded once on the runner side (SHA-256 recorded) and copied in with ``put_archive``. Model: opencode's
native provider (``anthropic/<model>``, key from the environment) or, with ``--base-url``, any OpenAI-compatible endpoint.
The key goes to the run exec only and is never written to a file.
"""
from __future__ import annotations

import json
import tarfile
import urllib.request
from pathlib import Path
from typing import Any

from . import containers as ct

OPENCODE_URL = "https://github.com/sst/opencode/releases/{version}/opencode-linux-x64.tar.gz"
OC_DIR = "/opencode"
HOME_DIR = "/opencode/home"
PROMPT_FILE = "/opencode/prompt.txt"
EVENTS_FILE = "/jllm/out/opencode-events.jsonl"
ENDPOINT_ID = "endpoint"
KEY_ENV = "OPENCODE_ENDPOINT_KEY"
DEFAULT_VERSION = "latest/download"  # a pinned release: "download/v1.2.3"


def model_id(provider: str | None, model: str, base_url: str | None) -> str:
    return f"{ENDPOINT_ID}/{model}" if base_url else f"{provider or 'anthropic'}/{model}"


def build_config(provider: str | None, model: str, base_url: str | None, max_output: int = 16384, context: int = 131072) -> dict[str, Any]:
    """Benchmark profile as the jllm one: file/shell tools allowed, no web, no sub-agents, no updates, no sharing."""
    cfg: dict[str, Any] = {
        "$schema": "https://opencode.ai/config.json", "autoupdate": False, "share": "disabled",
        "model": model_id(provider, model, base_url),
        "permission": {"edit": "allow", "bash": "allow", "webfetch": "deny", "task": "deny"},
    }
    if base_url:
        cfg["provider"] = {ENDPOINT_ID: {
            "npm": "@ai-sdk/openai-compatible", "name": "endpoint",
            "options": {"baseURL": base_url, "apiKey": "{env:" + KEY_ENV + "}"},
            "models": {model: {"name": model, "limit": {"context": context, "output": max_output}}}}}
    return cfg


def run_env(cfg: dict[str, Any], keys: dict[str, str], base_url: str | None) -> dict[str, str]:
    env = {
        "OPENCODE_CONFIG_CONTENT": json.dumps(cfg), "HOME": HOME_DIR, "XDG_CONFIG_HOME": HOME_DIR + "/.config",
        "XDG_DATA_HOME": HOME_DIR + "/.local/share", "XDG_CACHE_HOME": HOME_DIR + "/.cache", "OPENCODE_DISABLE_AUTOUPDATE": "1",
        "LANG": "C.UTF-8", "PYTHONDONTWRITEBYTECODE": "1", "GIT_TERMINAL_PROMPT": "0",
        "PATH": f"{OC_DIR}:/usr/local/bin:/usr/bin:/bin",
    }
    if base_url:
        env[KEY_ENV] = next(iter(keys.values()), "none")
    else:
        env.update(keys)
    return env


def command(provider: str | None, model: str, base_url: str | None) -> str:
    """The prompt is read from a file (no quoting, no command-line size limit through the exec API)."""
    return (f"exec {OC_DIR}/opencode run --format json -m '{model_id(provider, model, base_url)}' \"$(cat {PROMPT_FILE})\" "
            f"> {EVENTS_FILE}")


def parse_events(text: str) -> dict[str, int]:
    """Tokens and steps from ``opencode run --format json`` (``step-finish`` parts carry the counts). Best effort."""
    t = {"input": 0, "output": 0, "reasoning": 0, "cache_read": 0, "cache_creation": 0, "steps": 0}
    for line in text.splitlines():
        try:
            ev = json.loads(line)
        except ValueError:
            continue
        part = ev.get("part") if isinstance(ev, dict) else None
        if not isinstance(part, dict) or part.get("type") != "step-finish":
            continue
        tok = part.get("tokens") or {}
        cache = tok.get("cache") or {}
        t["steps"] += 1
        for k in ("input", "output", "reasoning"):
            t[k] += int(tok.get(k) or 0)
        t["cache_read"] += int(cache.get("read") or 0)
        t["cache_creation"] += int(cache.get("write") or 0)
    return t


def ensure_binary(cache_dir: Path, version: str = DEFAULT_VERSION) -> tuple[bytes, str]:
    """(tar for ``put`` holding ``opencode/opencode``, SHA-256 of the downloaded archive)."""
    cache_dir.mkdir(parents=True, exist_ok=True)
    gz = cache_dir / ("opencode-" + version.replace("/", "-") + "-linux-x64.tar.gz")
    out = gz.with_suffix(".oc.tar")
    if not gz.is_file():
        tmp = gz.with_suffix(".part")
        urllib.request.urlretrieve(OPENCODE_URL.format(version=version), tmp)  # noqa: S310 - fixed https host
        tmp.replace(gz)
    digest = ct.sha256_of(gz)
    if not out.is_file():
        with tarfile.open(gz, "r:gz") as src, tarfile.open(out, "w") as dst:
            for m in src.getmembers():
                if m.isfile() and m.name.rsplit("/", 1)[-1] == "opencode":
                    m.name = "opencode/opencode"
                    m.mode = 0o755
                    dst.addfile(m, src.extractfile(m))
                    break
            else:
                raise ct.ContainerError(f"no 'opencode' binary in {gz}")
    return out.read_bytes(), digest
