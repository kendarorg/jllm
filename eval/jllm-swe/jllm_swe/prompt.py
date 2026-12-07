"""What the agent is told. Only the issue text: no hints, no tests, no file names.

Fake modes replace the issue by a ``!cannedlist`` script for the fake provider: they check the chain (CLI, tool gate,
workdir, diff, scoring), not whether an issue is solved.

- ``gold``: applies the instance's gold ``patch`` through ``write_file`` + ``bash`` (a scored run resolves it);
- ``noop``: answers ``done`` only (empty patch, nothing resolved);
- ``edits``: writes the files of the instance field ``fake_edits`` (offline fixture tests).
"""

from __future__ import annotations

import json

from .instances import Instance

FAKE_MODES = ("gold", "noop", "edits")
GOLD_PATCH_PATH = "/tmp/gold.patch"
# The first entry is the reply to the ``!cannedlist`` command itself: no filler before it.
DONE = {"text": "done", "stopReason": "end_turn"}
MAX_PROMPT_BYTES = 100_000  # one argument of a Linux command line is limited to 128 KiB


def issue_prompt(inst: Instance) -> str:
    return inst.problem_statement


def fake_script(inst: Instance, mode: str) -> list[object]:
    """The canned responses of a fake mode. Tool calls are separate entries: the calls of one response run concurrently."""
    if mode == "noop":
        return [DONE]
    if mode == "gold":
        if not inst.gold_patch.strip():
            raise ValueError(f"{inst.instance_id}: no gold 'patch' in the instance (fake gold needs the dataset field)")
        return [
            {"toolUses": [{"name": "write_file", "input": {"path": GOLD_PATCH_PATH, "content": inst.gold_patch}}]},
            {"toolUses": [{"name": "bash", "input": {"command": f"cd /testbed && git apply {GOLD_PATCH_PATH}"}}]},
            DONE,
        ]
    if mode == "edits":
        uses = [{"name": "write_file", "input": {"path": e["path"], "content": e["content"]}} for e in inst.fake_edits]
        return ([{"toolUses": uses}] if uses else []) + [DONE]
    raise ValueError(f"unknown fake mode {mode!r}; one of {', '.join(FAKE_MODES)}")


def fake_prompt(inst: Instance, mode: str) -> str:
    prompt = "!cannedlist " + json.dumps(fake_script(inst, mode))
    if len(prompt.encode("utf-8")) > MAX_PROMPT_BYTES:
        raise ValueError(f"{inst.instance_id}: fake script too large for a command line ({len(prompt)} chars)")
    return prompt
