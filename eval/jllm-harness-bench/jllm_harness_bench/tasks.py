"""Task packages of the pinned upstream checkout: selection, prompt, seed workspace, grader inputs.

Runnable here: tasks with no hook module (hooks build state or services through the upstream controller), no environment
Dockerfile overlay and no semantic judge (the judge posts to ``/v1/chat/completions`` with a fixed key; no Anthropic).
"""
from __future__ import annotations

import csv
import io
import json
import tarfile
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import yaml

DEFAULT_DOMAIN = "Software Engineering"
SKIP_PARTS = ("__pycache__",)


@dataclass(frozen=True)
class Task:
    task_id: str
    title: str
    domain: str
    difficulty: str
    dir: Path
    meta: dict[str, Any]

    @property
    def timeout_sec(self) -> int:
        return int(self.meta.get("timeout_sec") or 600)

    @property
    def required_artifacts(self) -> list[str]:
        return [str(x) for x in self.meta.get("required_artifacts") or []]

    @property
    def mutation_contract(self) -> dict[str, Any]:
        return dict(self.meta.get("mutation_contract") or {})

    def unsupported(self) -> str | None:
        """Why this task cannot run with our runner, None when it can."""
        if self.meta.get("hooks_module"):
            return "hook module (state or services built by the upstream controller)"
        if (self.dir / "environment" / "Dockerfile").is_file():
            return "environment Dockerfile overlay"
        if self.meta.get("semantic_judge") is not None:
            return "semantic judge (needs an OpenAI-compatible endpoint with a fixed key)"
        if self.meta.get("oracle_module") or self.meta.get("oracle_spec"):
            return "legacy oracle"
        if len(self.prompt_files) != 1:
            return "multi-round prompt"
        if not str(self.meta.get("outcome_test") or "").strip():
            return "no outcome test"
        return None

    @property
    def prompt_files(self) -> list[str]:
        names = self.meta.get("prompt_files")
        return [str(x) for x in names] if names else [str(self.meta.get("prompt_file") or "prompt.txt")]

    @property
    def cases_json(self) -> str:
        name = str(self.meta.get("cases_file") or "tests/cases.yaml")
        data = yaml.safe_load((self.dir / name).read_text(encoding="utf-8"))
        return json.dumps(data, ensure_ascii=False, separators=(",", ":"))

    def prompt(self) -> str:
        """``instruction.md`` with ``$WORKSPACE`` resolved and the enforced change contract appended (as upstream renders it)."""
        text = (self.dir / self.prompt_files[0]).read_text(encoding="utf-8").replace("$WORKSPACE", "/workspace")
        c = self.mutation_contract

        def paths(key: str) -> str:
            items = c.get(key) or []
            return ", ".join(f"`{x}`" for x in items) if items else "none"

        return (
            text.rstrip()
            + "\n\n---\n\n## Enforced workspace change contract\n\n"
            + "The controller compares the final state of `/workspace` after every round with that round's starting state. "
            + "At the end of the round, only these final-state differences may remain:\n\n"
            + f"- Create: {paths('allowed_created')}\n- Modify: {paths('allowed_modified')}\n- Delete: {paths('allowed_deleted')}\n\n"
            + "Do not leave any other created, modified, or deleted path in `/workspace`; do not leave symlinks, special files, "
            + "or undeclared directories there. Put persistent scratch helpers in `/runtime` and single-round temporary files in `/tmp`.\n"
        )

    def seed_dir(self) -> Path | None:
        d = self.dir / str(self.meta.get("workspace_dir") or "workspace")
        return d if d.is_dir() else None


def load_tasks(upstream: Path) -> list[Task]:
    out = []
    with open(upstream / "catalog" / "task_catalog.csv", encoding="utf-8", newline="") as f:
        for r in csv.DictReader(f):
            d = upstream / "tasks" / r["task_id"]
            meta = yaml.safe_load((d / "task.yaml").read_text(encoding="utf-8"))
            out.append(Task(r["task_id"], r["title"], r["domain"], r["difficulty"], d, meta))
    return out


def select(tasks: list[Task], *, domain: str = DEFAULT_DOMAIN, ids: list[str] | None = None, limit: int | None = None,
           include_unsupported: bool = False) -> list[Task]:
    """Tasks of one domain, sorted by id, minus the unsupported ones; ``ids`` picks exact ids (unsupported or foreign: error)."""
    by_id = {t.task_id: t for t in tasks}
    if ids:
        missing = [i for i in ids if i not in by_id]
        if missing:
            raise ValueError(f"unknown task id: {', '.join(missing)}")
        out = [by_id[i] for i in ids]
        wrong = [t.task_id for t in out if t.domain != domain]
        if wrong:
            raise ValueError(f"not in domain {domain!r}: {', '.join(wrong)}")
        bad = [f"{t.task_id}: {t.unsupported()}" for t in out if t.unsupported()]
        if bad and not include_unsupported:
            raise ValueError("unsupported task(s): " + "; ".join(bad))
    else:
        out = sorted((t for t in tasks if t.domain == domain), key=lambda t: t.task_id)
        if not include_unsupported:
            out = [t for t in out if not t.unsupported()]
    return out[:limit] if limit else out


def _skip(rel: Path) -> bool:
    return any(p in SKIP_PARTS for p in rel.parts) or rel.suffix == ".pyc" or rel.name == ".DS_Store"


def dir_tar(root: Path | None, prefix: str, *, owner: int = 1000) -> bytes:
    """A tar of a directory under ``prefix`` (``workspace``), plain files and directories only, files owned by ``owner``."""
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as tar:
        def add_dir(name: str) -> None:
            i = tarfile.TarInfo(name)
            i.type, i.mode, i.mtime, i.uid, i.gid = tarfile.DIRTYPE, 0o777, int(time.time()), owner, owner
            tar.addfile(i)
        add_dir(prefix)
        if root is not None:
            for p in sorted(root.rglob("*")):
                rel = p.relative_to(root)
                if _skip(rel):
                    continue
                if p.is_symlink():
                    raise ValueError(f"symlink in task seed: {p}")
                name = f"{prefix}/{rel.as_posix()}"
                if p.is_dir():
                    add_dir(name)
                elif p.is_file():
                    i = tarfile.TarInfo(name)
                    data = p.read_bytes()
                    i.size, i.mode, i.mtime, i.uid, i.gid = len(data), 0o666 | (0o111 if p.stat().st_mode & 0o111 else 0), int(time.time()), owner, owner
                    tar.addfile(i, io.BytesIO(data))
    return buf.getvalue()
