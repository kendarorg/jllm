"""opencode (public coding agent) on SWE-bench instances, inside the official instance containers.

Same arrangement as the jllm run: one container per instance (``/testbed`` at ``base_commit``), history stripped, the
issue text as the only prompt, ``git diff`` as the prediction, scored later by the official harness. The agent binary is
downloaded once on the runner side (checked against its SHA-256, which is recorded) and copied in with ``put_archive``;
nothing is bind-mounted, so a remote daemon works.

Layout inside the container::

    /opencode/opencode      the agent binary (Linux x64)
    /opencode/home/         empty home (XDG dirs below it), so no user configuration is read
    /opencode/prompt.txt    the issue text
    /jllm/out/              exec logs (see ``container.InstanceContainer.sh``)

The model is any OpenAI-compatible endpoint (llama.cpp, vLLM, ...), declared through ``OPENCODE_CONFIG_CONTENT``; a key
is given to the run exec only and is never written to a file.
"""

from __future__ import annotations

import json
import shlex
import tarfile
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from . import container, workspace
from .instances import Instance

OPENCODE_URL = "https://github.com/sst/opencode/releases/{version}/opencode-linux-x64.tar.gz"
OC_DIR = "/opencode"
HOME_DIR = "/opencode/home"
PROMPT_FILE = "/opencode/prompt.txt"
EVENTS_FILE = "/jllm/out/opencode-events.jsonl"
PROVIDER_ID = "endpoint"
KEY_ENV = "OPENCODE_ENDPOINT_KEY"


@dataclass(frozen=True)
class OpenCodeSpec:
    model: str
    base_url: str
    context: int = 131072
    max_output: int = 16384
    timeout: int = 7200
    memory: str = "4g"
    cpus: float = 2.0
    network: str = "bridge"  # open: the model endpoint is on the LAN and opencode may fetch its provider package
    version: str = "latest/download"  # a pinned release: "download/v1.2.3"


def release_url(version: str) -> str:
    return OPENCODE_URL.format(version=version)


def build_config(spec: OpenCodeSpec) -> dict[str, Any]:
    """Benchmark profile: every file/shell tool allowed, no web, no sub-agents (as the jllm profile), no updates, no sharing."""
    return {
        "$schema": "https://opencode.ai/config.json",
        "autoupdate": False,
        "share": "disabled",
        "model": f"{PROVIDER_ID}/{spec.model}",
        "permission": {"edit": "allow", "bash": "allow", "webfetch": "deny", "task": "deny"},
        "provider": {
            PROVIDER_ID: {
                "npm": "@ai-sdk/openai-compatible",
                "name": "endpoint",
                "options": {"baseURL": spec.base_url, "apiKey": "{env:" + KEY_ENV + "}"},
                "models": {spec.model: {"name": spec.model, "limit": {"context": spec.context, "output": spec.max_output}}},
            }
        },
    }


def run_env(spec: OpenCodeSpec, key: str) -> dict[str, str]:
    return {
        "OPENCODE_CONFIG_CONTENT": json.dumps(build_config(spec)),
        KEY_ENV: key or "none",
        "HOME": HOME_DIR,
        "XDG_CONFIG_HOME": HOME_DIR + "/.config",
        "XDG_DATA_HOME": HOME_DIR + "/.local/share",
        "XDG_CACHE_HOME": HOME_DIR + "/.cache",
        "OPENCODE_DISABLE_AUTOUPDATE": "1",
        "PATH": f"{OC_DIR}:{container.CONDA_PATH}:{container.BASE_PATH}",
    }


def command(spec: OpenCodeSpec) -> str:
    """The agent call: the issue is read from a file (no quoting, no command-line size limit through the exec API)."""
    return (
        f"cd {container.REPO_DIR} && {OC_DIR}/opencode run --format json "
        f"-m {shlex.quote(f'{PROVIDER_ID}/{spec.model}')} \"$(cat {PROMPT_FILE})\" > {EVENTS_FILE}"
    )


def parse_events(text: str) -> dict[str, int]:
    """Tokens and steps from ``opencode run --format json`` (one JSON event per line; ``step_finish`` parts carry the
    token counts). Best effort: unknown lines are skipped."""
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
        t["input"] += int(tok.get("input") or 0)
        t["output"] += int(tok.get("output") or 0)
        t["reasoning"] += int(tok.get("reasoning") or 0)
        t["cache_read"] += int(cache.get("read") or 0)
        t["cache_creation"] += int(cache.get("write") or 0)
    return t


# ---- the binary

def ensure_binary(cache_dir: Path, version: str) -> tuple[Path, str]:
    """(tar for ``put_archive('/')`` holding ``opencode/opencode``, SHA-256 of the downloaded archive)."""
    cache_dir.mkdir(parents=True, exist_ok=True)
    gz = cache_dir / ("opencode-" + version.replace("/", "-") + "-linux-x64.tar.gz")
    out = gz.with_suffix(".oc.tar")
    if not gz.is_file():
        tmp = gz.with_suffix(".part")
        urllib.request.urlretrieve(release_url(version), tmp)  # noqa: S310 - fixed https host
        tmp.replace(gz)
    digest = container.sha256_of(gz)
    if not out.is_file():
        with tarfile.open(gz, "r:gz") as src, tarfile.open(out, "w") as dst:
            for m in src.getmembers():
                if m.isfile() and m.name.rsplit("/", 1)[-1] == "opencode":
                    m.name = "opencode/opencode"
                    m.mode = 0o755
                    dst.addfile(m, src.extractfile(m))
                    break
            else:
                raise container.ContainerError(f"no 'opencode' binary in {gz}")
    return out, digest


# ---- one instance

def _write(dir_: Path, name: str, data: str) -> None:
    dir_.mkdir(parents=True, exist_ok=True)
    (dir_ / name).write_text(data, encoding="utf-8")


def run_instance(client, inst: Instance, spec: OpenCodeSpec, binary_tar: Path, key: str, out: Path, tag: str) -> dict[str, Any]:
    """Runs the agent on one instance; writes ``<out>/<id>/`` (patch.diff, events, tokens.json); returns the row."""
    d = out / inst.instance_id
    row: dict[str, Any] = {"instance_id": inst.instance_id, "outcome": "setup_failed", "patch": ""}
    c = container.InstanceContainer(
        client, container.ensure_image(client, inst.instance_id), container.safe_name("opencode", tag, inst.instance_id),
        memory=spec.memory, cpus=spec.cpus, network=spec.network,
    )
    try:
        c.start()
        c.put(container.tar_stream(dirs=("jllm", "jllm/out", "opencode", "opencode/home")))
        c.put(binary_tar)
        c.put(container.tar_stream(files={"opencode/prompt.txt": inst.problem_statement.encode("utf-8")}))
        anchor = workspace.strip_history(c.git)
        workspace.check_history(c.git, inst.base_commit)
        r = c.sh(command(spec), env=run_env(spec, key), timeout=spec.timeout, workdir=container.REPO_DIR)
        row["outcome"] = "timeout" if r.rc is None else ("completed" if r.rc == 0 else f"exit_{r.rc}")
        if r.rc is None:
            c.sh("pkill -f /opencode/opencode || true", timeout=30)
        events = (c.read(EVENTS_FILE) or b"").decode("utf-8", "replace")
        row["tokens"] = parse_events(events)
        row["patch"] = workspace.diff(c.git, anchor)
        _write(d, "opencode-events.jsonl", events)
        _write(d, "stderr.txt", r.err)
        _write(d, "patch.diff", row["patch"])
        _write(d, "tokens.json", json.dumps(row["tokens"]))
    except (container.ContainerError, RuntimeError) as e:
        row["error"] = str(e)[:500]
        _write(d, "error.txt", str(e))
    finally:
        try:
            c.remove()
        except container.ContainerError:
            pass
    return row


def run_batch(spec: OpenCodeSpec, instances: list[Instance], out: Path, key: str, workers: int, cache_dir: Path) -> dict[str, Any]:
    """Runs the instances (``workers`` at a time), skipping those already in ``preds.json``; writes ``preds.json``."""
    client = container.connect()
    binary_tar, digest = ensure_binary(cache_dir, spec.version)
    preds_file = out / "preds.json"
    preds: dict[str, Any] = json.loads(preds_file.read_text(encoding="utf-8")) if preds_file.is_file() else {}
    todo = [i for i in instances if i.instance_id not in preds]
    tag = out.parent.name + "-" + out.name

    def job(inst: Instance) -> dict[str, Any]:
        return run_instance(client, inst, spec, binary_tar, key, out, tag)

    with ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
        for row in pool.map(job, todo):
            print(f"{row['instance_id']}: {row['outcome']} ({len(row['patch'])} B patch){' ' + row['error'] if 'error' in row else ''}", flush=True)
            if row["outcome"] == "setup_failed":
                continue  # not recorded: a rerun (--resume) tries it again
            preds[row["instance_id"]] = {"model_patch": row["patch"], "outcome": row["outcome"]}
            preds_file.write_text(json.dumps(preds, indent=1), encoding="utf-8")
    run_json = {"agent": "opencode", "spec": spec.__dict__, "opencode_sha256": digest}
    (out / "run.json").write_text(json.dumps(run_json, indent=1), encoding="utf-8")
    return preds


def load_instances(dataset: str, split: str, ids: list[str]) -> list[Instance]:
    from datasets import load_dataset

    rows = {r["instance_id"]: r for r in load_dataset(dataset, split=split)}
    missing = [i for i in ids if i not in rows]
    if missing:
        raise SystemExit(f"ERROR: not in {dataset}: {', '.join(missing)}")
    return [Instance(i, rows[i]["repo"], rows[i]["base_commit"], rows[i]["problem_statement"], dict(rows[i])) for i in ids]

