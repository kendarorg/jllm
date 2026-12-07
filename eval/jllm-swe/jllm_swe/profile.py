"""The fixed benchmark profile: the settings file every run uses and the hashes recorded with a run."""

from __future__ import annotations

import hashlib
import json
import zipfile
from pathlib import Path

SETTINGS_FILE = Path(__file__).resolve().parent.parent / "settings.json"
SYSTEM_PROMPT_RESOURCE = "agent-harness/prompts/system-prompt.md"

# Tools a benchmark run must not offer: the network, other servers, sub-agents.
REQUIRED_DENY = ("web_fetch", "web_download", "web_search", "wikipedia_search", "task", "mcp__.*")
# Sections that would bring the user's own configuration into the run.
EMPTY_SECTIONS = ("mcpServers", "restApis", "skills", "agents", "providers", "plugins")


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with Path(path).open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def system_prompt_sha256(jar: Path, extra_file: Path | None = None) -> str:
    """SHA-256 of the default system prompt packed in the jar (plus the ``--system-prompt-file`` text, when given)."""
    h = hashlib.sha256()
    with zipfile.ZipFile(jar) as z:
        try:
            h.update(z.read(SYSTEM_PROMPT_RESOURCE))
        except KeyError:
            return "unknown (no " + SYSTEM_PROMPT_RESOURCE + " in the jar)"
    if extra_file is not None:
        h.update(Path(extra_file).read_bytes())
    return h.hexdigest()


def settings_problems(settings: dict) -> list[str]:
    """What is wrong with a benchmark settings document; empty when it is a valid profile."""
    out: list[str] = []
    deny = list((settings.get("permissions") or {}).get("deny") or [])
    for rule in REQUIRED_DENY:
        if rule not in deny:
            out.append(f"permissions.deny lacks '{rule}'")
    for name in EMPTY_SECTIONS:
        if settings.get(name):
            out.append(f"'{name}' must be empty in the benchmark profile")
    for p in settings.get("providers") or []:
        if isinstance(p, dict) and p.get("fast"):
            out.append("a fast provider is set (auto mode would run the classifier)")
    if settings.get("defaultProvider"):
        out.append("defaultProvider must not be set: the provider comes from the command line")
    return out


def load_settings(path: Path = SETTINGS_FILE) -> dict:
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    problems = settings_problems(data)
    if problems:
        raise ValueError(f"{path}: " + "; ".join(problems))
    return data
