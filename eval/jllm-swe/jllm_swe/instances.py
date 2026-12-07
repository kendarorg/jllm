"""SWE-bench instances read from a JSONL file (one object per line, official field names)."""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any


@dataclass(frozen=True)
class Instance:
    instance_id: str
    repo: str  # "owner/name"
    base_commit: str
    problem_statement: str
    raw: dict[str, Any] = field(default_factory=dict, compare=False)

    @property
    def gold_patch(self) -> str:
        """The reference fix (dataset field ``patch``); only used by ``--fake gold``, never shown to the agent."""
        return str(self.raw.get("patch") or "")

    @property
    def fake_edits(self) -> list[dict[str, str]]:
        """Fake-provider scenario: files to write ``[{path, content}]``; only used with ``--fake edits``."""
        return list(self.raw.get("fake_edits") or [])


def load_instances(path: str | Path, ids: list[str] | None = None, limit: int | None = None) -> list[Instance]:
    out: list[Instance] = []
    for n, line in enumerate(Path(path).read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            d = json.loads(line)
            inst = Instance(d["instance_id"], d["repo"], d["base_commit"], d["problem_statement"], d)
        except (ValueError, KeyError) as e:
            raise ValueError(f"{path}:{n}: bad instance ({e!r})") from e
        if ids and inst.instance_id not in ids:
            continue
        out.append(inst)
    if limit is not None:
        out = out[:limit]
    return out
