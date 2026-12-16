"""mini-SWE-agent (bash-only public reference agent) as the agent of a harness-bench task: same container, prompt, workspace
and upstream grader as the jllm run. It runs *inside* the agent container (its local environment, cwd ``/workspace``), so
nothing special is needed on the daemon; the package is installed in a derived image (built once).

Model: a litellm name (``anthropic/claude-haiku-5-5``), key from the environment. Step limit = ``--max-turns``, no cost cap.
"""
from __future__ import annotations

import json
import shlex

from . import containers as ct
from .images import AGENT_TAG, _build, _context, _have, ensure_agent_image

MINI_TAG = "jllm-hb-mini:1"
MINI_DOCKERFILE = f"""\
FROM {AGENT_TAG}
ARG MINI_VERSION=
RUN pip install --no-cache-dir "mini-swe-agent${{MINI_VERSION}}"
"""
PROMPT_FILE = "/mini/task.txt"
TRAJ_FILE = "/jllm/out/mini-traj.json"
HOME_DIR = "/mini/home"


def ensure_mini_image(client, log=print) -> str:
    ensure_agent_image(client, log)
    if not _have(client, MINI_TAG):
        _build(client, MINI_TAG, _context({"Dockerfile": MINI_DOCKERFILE.encode()}), log)
    return MINI_TAG


def model_name(provider: str | None, model: str) -> str:
    return model if "/" in model else f"{provider or 'anthropic'}/{model}"


def command(provider: str | None, model: str, max_turns: int, base_url: str | None = None) -> str:
    return ("exec mini -y --exit-immediately -m " + shlex.quote(model_name(provider, model))
            + f" -c mini.yaml -c agent.step_limit={max_turns} -c agent.cost_limit=0"
            + (f" -c model.model_kwargs.api_base={shlex.quote(base_url)}" if base_url else "")
            + f" -o {TRAJ_FILE} -t \"$(cat {PROMPT_FILE})\"")


def run_env(keys: dict[str, str]) -> dict[str, str]:
    return {**keys, "HOME": HOME_DIR, "MSWEA_CONFIGURED": "true", "MSWEA_SILENT_STARTUP": "1", "MSWEA_COST_TRACKING": "ignore_errors",
            "MSWEA_GLOBAL_CONFIG_DIR": HOME_DIR + "/cfg", "LANG": "C.UTF-8", "PYTHONDONTWRITEBYTECODE": "1",
            "GIT_TERMINAL_PROMPT": "0", "PATH": "/usr/local/bin:/usr/bin:/bin"}


def parse_traj(text: str) -> dict[str, int]:
    """Steps and tokens from the trajectory (fields differ between versions: best effort, as ``mini_score.tokens``)."""
    t = {"input": 0, "output": 0, "cache_read": 0, "cache_creation": 0, "steps": 0}
    try:
        data = json.loads(text)
    except ValueError:
        return t
    for m in data.get("messages", []):
        if m.get("role") == "assistant":
            t["steps"] += 1
        u = (m.get("extra", {}).get("response", {}) or {}).get("usage") or m.get("usage") or {}
        prompt = u.get("prompt_tokens") or u.get("input_tokens") or 0
        d = u.get("prompt_tokens_details") or {}
        read = d.get("cached_tokens") or u.get("cache_read_input_tokens") or 0
        made = u.get("cache_creation_input_tokens") or d.get("cache_creation_tokens") or 0
        t["input"] += max(prompt - read - made, 0)
        t["output"] += u.get("completion_tokens") or u.get("output_tokens") or 0
        t["cache_read"] += read
        t["cache_creation"] += made
    return t
