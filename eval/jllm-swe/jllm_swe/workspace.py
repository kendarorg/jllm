"""Repository state before and after the agent: history strip, history check and the patch.

Everything works through a ``Git`` callable (``git(*args) -> stdout``, raising ``RuntimeError`` on failure), so the
same code runs on a host checkout (fake smoke runs) and inside the instance container.
"""

from __future__ import annotations

import subprocess
from pathlib import Path
from typing import Callable

Git = Callable[..., str]

# Never part of a prediction: jllm's own state and what builds and test runs leave behind.
EXCLUDED = (
    ".jllm/**",
    "**/__pycache__/**",
    "**/*.pyc",
    "**/.pytest_cache/**",
    "**/*.egg-info/**",
    "build/**",
    "dist/**",
    ".tox/**",
    ".venv/**",
)
PATHSPEC = [".", *(f":(exclude,glob){p}" for p in EXCLUDED)]

# The SWE-bench instance images end with this commit on top of ``base_commit`` (setup changes, usually none).
SETUP_COMMIT_SUBJECT = "SWE-bench"


def host_git(cwd: Path) -> Git:
    def run(*args: str) -> str:
        p = subprocess.run(
            ["git", "-c", "core.autocrlf=false", *args], cwd=cwd, capture_output=True, text=True, encoding="utf-8", errors="replace"
        )
        if p.returncode != 0:
            raise RuntimeError(f"git {' '.join(args)} failed in {cwd}: {p.stderr.strip()}")
        return p.stdout

    return run


def prepare(source: str, base_commit: str, dest: Path) -> tuple[Git, str]:
    """Host checkout of ``base_commit`` only (``git init`` + ``git fetch --depth 1``; no remote, no other history).

    Returns the git callable and the commit the patch is taken against.
    """
    if dest.exists() and any(dest.iterdir()):
        raise FileExistsError(f"workdir not empty: {dest}")
    dest.mkdir(parents=True, exist_ok=True)
    git = host_git(dest)
    git("init", "--quiet")
    git("fetch", "--quiet", "--depth", "1", source, base_commit)
    git("checkout", "--quiet", "--detach", "FETCH_HEAD")
    anchor = strip_history(git)
    check_history(git, base_commit)
    return git, anchor


def refs(git: Git) -> list[str]:
    return [r for r in git("for-each-ref", "--format=%(refname)").splitlines() if r.strip()]


def strip_history(git: Git) -> str:
    """Leaves one local branch at the current HEAD and nothing else reachable; returns that commit.

    Removes every remote and every ref, points a new branch ``jllm-base`` at HEAD (working tree and index stay as they
    are), expires the reflog and prunes everything unreachable, so the commits after the base are gone from the object
    database too.
    """
    anchor = git("rev-parse", "HEAD").strip()
    for remote in git("remote").split():
        git("remote", "remove", remote)
    for ref in refs(git):
        git("update-ref", "-d", ref)
    git("update-ref", "refs/heads/jllm-base", anchor)
    git("symbolic-ref", "HEAD", "refs/heads/jllm-base")
    git("reflog", "expire", "--expire=now", "--all")
    git("gc", "--prune=now", "--quiet")
    return anchor


def history_problems(rev_all: str, rev_head: str, ahead_subjects: list[str]) -> list[str]:
    """Checks of the history after ``strip_history``; empty when clean.

    ``rev_all`` / ``rev_head``: output of ``git rev-list --all`` / ``git rev-list HEAD``. ``ahead_subjects``: the
    subjects of the commits between ``base_commit`` and HEAD: none, or the one setup commit of the instance image.
    """
    out: list[str] = []
    if set(rev_all.split()) != set(rev_head.split()):
        extra = sorted(set(rev_all.split()) - set(rev_head.split()))
        out.append(f"{len(extra)} commit(s) reachable that HEAD does not contain")
    if len(ahead_subjects) > 1 or any(s.strip() != SETUP_COMMIT_SUBJECT for s in ahead_subjects):
        out.append("HEAD is not base_commit nor its setup commit: " + "; ".join(ahead_subjects[:3]))
    return out


def check_history(git: Git, base_commit: str) -> None:
    """Raises RuntimeError when anything after ``base_commit`` is reachable (the caller reports ``setup_failed``)."""
    ahead = git("log", "--format=%s", f"{base_commit}..HEAD").splitlines()
    problems = history_problems(git("rev-list", "--all"), git("rev-list", "HEAD"), ahead)
    if problems:
        raise RuntimeError("history not clean: " + "; ".join(problems))


def diff(git: Git, anchor: str) -> str:
    """Everything changed against ``anchor``, new files included, without the excluded paths."""
    # `add` takes no exclude pathspecs: git refuses them when one names an ignored folder (build/). The exclusions
    # apply to the diff, so excluded files may sit in the index but never in the patch.
    git("add", "-A", "--", ".")
    return git("diff", "--cached", "--binary", anchor, "--", *PATHSPEC)


def patch_stats(patch: str) -> tuple[int, int]:
    """(bytes, files) of a patch."""
    files = sum(1 for line in patch.splitlines() if line.startswith("diff --git "))
    return len(patch.encode("utf-8")), files
