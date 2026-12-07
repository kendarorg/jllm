"""What the agent is told. Only the issue text: no hints, no tests, no file names."""

from __future__ import annotations

import json

from .instances import Instance


def issue_prompt(inst: Instance) -> str:
    return inst.problem_statement


def fake_prompt(inst: Instance) -> str:
    """Scenario for the fake provider (``!cannedlist``): write the files of ``fake_edits``, then answer ``done``.

    Exercises the whole chain (CLI, tool gate, workdir, diff, predictions) without a model. It replaces the issue text,
    so a fake run says nothing about solving the issue.
    """
    uses = [{"name": "write_file", "input": {"path": e["path"], "content": e["content"]}} for e in inst.fake_edits]
    canned: list[object] = [{"toolUses": uses}] if uses else []
    canned.append("done")
    return "!cannedlist " + json.dumps(canned)
