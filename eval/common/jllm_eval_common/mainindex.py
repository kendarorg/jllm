"""The main index ``eval/index.md``: one row per full run of every harness, newest first.

Sources, under ``eval/results/``:

- ``swe/index.md``: the jllm runs, already collapsed one row per run (see ``report.update_index``);
- ``mini/<stamp>/batch-NN/summary.md``: the mini-SWE-agent batches, collapsed here into one row per ``<stamp>``.

Any other harness that keeps a ``<benchmark>/index.md`` in the same format is picked up too (``HARNESS`` names it).
"""

from __future__ import annotations

import re
from pathlib import Path

from .report import human

HARNESS = {"swe": "jllm", "mini": "mini-swe-agent"}
HEADER = (
    "| Date | Harness | Run | Model | Status | Passed | Pass rate | Cost USD | Cost/task | Tokens | Tokens/task | Commit |\n"
    "|---|---|---|---|---|---|---|---|---|---|---|---|\n"
)
_LINK = re.compile(r"\]\(([^)]+)\)")


def _cells(line: str) -> list[str]:
    return [c.strip() for c in line.strip().strip("|").split(" | ")]


def _index_rows(results: Path, bench: str, harness: str) -> list[list[str]]:
    """Rows of ``<bench>/index.md`` (Date, Run, Model, Status, Passed, Rate, Cost, Cost/task, [Tokens, Tokens/task,] Commit)."""
    index = results / bench / "index.md"
    out: list[list[str]] = []
    if not index.is_file():
        return out
    for line in index.read_text(encoding="utf-8").splitlines():
        if not (line.startswith("| 2") and "](" in line):
            continue
        c = _cells(line)
        if len(c) == 9:  # an index from before the Tokens columns
            c = c[:8] + ["-", "-", c[8]]
        if len(c) != 11:
            continue
        c[1] = _LINK.sub(lambda m: f"](results/{bench}/{m[1]})", c[1])
        out.append([c[0], harness, *c[1:]])
    return out


def _mini_rows(results: Path, harness: str) -> list[list[str]]:
    out: list[list[str]] = []
    for run in sorted((results / "mini").glob("[0-9]*-[0-9]*")):
        if not run.is_dir():
            continue
        batches = sorted(p for p in run.glob("batch-*") if p.is_dir())
        passed = tasks = tok = 0
        done = 0
        models: dict[str, None] = {}
        for b in batches:
            f = b / "summary.md"
            text = f.read_text(encoding="utf-8") if f.is_file() else ""
            m = re.search(r"^- Resolved: (\d+)/(\d+)", text, re.MULTILINE)
            if not m:
                continue
            done += 1
            passed, tasks = passed + int(m[1]), tasks + int(m[2])
            if t := re.search(r"^- Tokens: (\d+) total", text, re.MULTILINE):
                tok += int(t[1])
            if mo := re.search(r"^- Model: (.+)$", text, re.MULTILINE):
                models[mo[1].strip()] = None
        if not tasks:
            continue
        d = re.match(r"(\d{4})(\d{2})(\d{2})", run.name)
        date = f"{d[1]}-{d[2]}-{d[3]}" if d else ""
        status = "final" if done == len(batches) else f"incomplete ({done}/{len(batches)} batches)"
        link = f"results/mini/{run.name}/{batches[0].name}/summary.md"
        out.append([
            date, harness, f"[{run.name}]({link}) ({done} batches)", ", ".join(models), status, f"{passed}/{tasks}",
            f"{passed / tasks:.1%}", "-", "-", human(tok), human(tok // tasks), "-",
        ])
    return out


def _run_key(row: list[str]) -> tuple[str, str]:
    """(harness, run id) of a row: the text of the run link."""
    return row[1], re.sub(r"^\[([^\]]+)\].*$", r"\1", row[2])


def _kept_rows(out: Path, generated: list[list[str]]) -> list[list[str]]:
    """Rows already in ``out`` that no source regenerates (added by hand, or their results are gone): they stay."""
    if not out.is_file():
        return []
    have = {_run_key(r) for r in generated}
    kept = []
    for line in out.read_text(encoding="utf-8").splitlines():
        if line.startswith("| 2") and "](" in line and len(c := _cells(line)) == 12 and _run_key(c) not in have:
            kept.append(c)
    return kept


def write_main_index(results: Path, out: Path | None = None) -> Path:
    """Rebuilds ``<results>/../index.md`` (or ``out``) from the per-harness results; returns the file."""
    out = out or results.parent / "index.md"
    rows: list[list[str]] = []
    benches = sorted(p.name for p in results.iterdir() if p.is_dir() and not p.name.startswith("_"))
    for bench in benches:
        harness = HARNESS.get(bench, bench)
        rows += _mini_rows(results, harness) if bench == "mini" else _index_rows(results, bench, harness)
    rows += _kept_rows(out, rows)
    rows.sort(key=lambda r: (r[0], r[2]), reverse=True)
    body = "".join("| " + " | ".join(r) + " |\n" for r in rows)
    notes = ""  # the hand-written "## Notes" section at the end survives a rebuild
    if out.is_file() and (i := (text := out.read_text(encoding="utf-8")).find("\n## Notes")) >= 0:
        notes = text[i:].rstrip("\n") + "\n"
    out.write_text("# eval runs\n\nOne row per full run of every harness, newest first.\n\n" + HEADER + body + notes, encoding="utf-8", newline="\n")
    return out
