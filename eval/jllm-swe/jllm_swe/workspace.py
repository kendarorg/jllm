"""Repository checkout at ``base_commit`` and the patch the agent left behind."""

from __future__ import annotations

import subprocess
from pathlib import Path

# jllm's own state inside the workdir: never part of a prediction.
EXCLUDE = (":(exclude).jllm", ":(exclude).jllm/**")


def git(cwd: Path, *args: str, check: bool = True) -> str:
    p = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True, encoding="utf-8", check=False)
    if check and p.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed in {cwd}: {p.stderr.strip()}")
    return p.stdout


def prepare(source: str, base_commit: str, dest: Path) -> None:
    """Clones ``source`` (URL or local path) into ``dest`` and checks out ``base_commit`` (detached)."""
    if dest.exists() and any(dest.iterdir()):
        raise FileExistsError(f"workdir not empty: {dest}")
    dest.parent.mkdir(parents=True, exist_ok=True)
    p = subprocess.run(["git", "clone", "--quiet", "--no-checkout", source, str(dest)], capture_output=True, text=True)
    if p.returncode != 0:
        raise RuntimeError(f"git clone {source} failed: {p.stderr.strip()}")
    git(dest, "checkout", "--quiet", "--detach", base_commit)


def diff(workdir: Path) -> str:
    """Everything changed against HEAD, new files included, without jllm's own folder."""
    git(workdir, "add", "-A", "--", ".", *EXCLUDE)
    out = git(workdir, "diff", "--cached", "--binary", "HEAD", "--", ".", *EXCLUDE)
    return out
