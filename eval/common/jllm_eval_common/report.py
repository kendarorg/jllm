"""Markdown summary of one benchmark run and the history index of all runs of a benchmark.

Layout under ``eval/results/``::

    <benchmark>/index.md              one row per run, newest first (upserted by run id; the batches <stamp>-bNN of one run are one row)
    <benchmark>/<run_id>/summary.md   parameters, totals and one row per task
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

INDEX_HEADER = (
    "| Date | Run | Model | Status | Passed | Pass rate | Cost USD | Cost/task | Tokens | Tokens/task | Duration | jllm commit |\n"
    "|---|---|---|---|---|---|---|---|---|---|---|---|\n"
)

# Headline label of the result column -> the words of a pass and of a fail in the task table.
LABELS: dict[str, tuple[str, str]] = {
    "Passed": ("pass", "fail"),
    "Patch": ("patch", "empty"),  # before scoring: a non-empty patch is not a pass
    "Resolved": ("resolved", "unresolved"),
}


def fmt_duration(seconds: int | float | None) -> str:
    """``13h 20m``, ``15m 02s``, ``42s``; ``-`` when unknown."""
    if seconds is None:
        return "-"
    s = int(round(seconds))
    h, rest = divmod(s, 3600)
    m, sec = divmod(rest, 60)
    return f"{h}h {m:02d}m" if h else f"{m}m {sec:02d}s" if m else f"{sec}s"


@dataclass(frozen=True)
class TaskRow:
    task_id: str
    passed: bool | None  # None: not scored (error, skipped)
    outcome: str
    turns: int = 0
    cost_usd: float = 0.0
    duration_ms: int = 0
    over_cap: tuple[str, ...] = ()
    error: str | None = None
    trial: int = 1
    denied: int = 0
    patch_bytes: int | None = None
    patch_files: int | None = None
    tokens_in: int = 0  # uncached input
    tokens_out: int = 0
    cache_read: int = 0
    cache_write: int = 0

    @property
    def tokens(self) -> int:
        return self.tokens_in + self.tokens_out + self.cache_read + self.cache_write

    @property
    def counted_pass(self) -> bool:
        """A task over a cap never counts as passed."""
        return bool(self.passed) and not self.over_cap


@dataclass(frozen=True)
class RunInfo:
    benchmark: str
    run_id: str
    date: str  # ISO date-time of the start
    model: str
    commit: str
    params: dict[str, Any] = field(default_factory=dict)
    label: str = "Passed"  # key of LABELS
    unfinished: int = 0  # tasks not run (yet): the run is incomplete and is not reported as final
    capped: bool = False  # a cost cap was set: never a benchmark result
    fake: bool = False  # no model: kept out of the benchmark index
    duration_s: int | None = None  # wall-clock seconds of the whole run; None when not measured

    @property
    def status(self) -> str:
        if self.unfinished:
            return f"incomplete ({self.unfinished} unfinished)"
        if self.fake:
            return "fake (not a benchmark result)"
        return "capped (not a benchmark result)" if self.capped else "final"


@dataclass(frozen=True)
class Totals:
    tasks: int
    passed: int
    cost_usd: float
    over_cap: int
    errors: int
    tokens_in: int = 0
    tokens_out: int = 0
    cache_read: int = 0
    cache_write: int = 0

    @property
    def tokens(self) -> int:
        return self.tokens_in + self.tokens_out + self.cache_read + self.cache_write

    @property
    def tokens_per_task(self) -> int:
        return self.tokens // self.tasks if self.tasks else 0

    @property
    def pass_rate(self) -> float:
        return self.passed / self.tasks if self.tasks else 0.0

    @property
    def cost_per_task(self) -> float:
        return self.cost_usd / self.tasks if self.tasks else 0.0


def totals(rows: list[TaskRow]) -> Totals:
    return Totals(
        tasks=len(rows),
        passed=sum(1 for r in rows if r.counted_pass),
        cost_usd=sum(r.cost_usd for r in rows),
        over_cap=sum(1 for r in rows if r.over_cap),
        errors=sum(1 for r in rows if r.passed is None),
        tokens_in=sum(r.tokens_in for r in rows),
        tokens_out=sum(r.tokens_out for r in rows),
        cache_read=sum(r.cache_read for r in rows),
        cache_write=sum(r.cache_write for r in rows),
    )


def trial_stats(rows: list[TaskRow]) -> dict[str, float] | None:
    """Over the trials of each task: mean pass rate, pass@k (any trial passed) and pass^k (all trials passed).

    None when every task has a single trial.
    """
    per: dict[str, list[bool]] = {}
    for r in rows:
        if r.passed is not None:
            per.setdefault(r.task_id, []).append(r.counted_pass)
    k = max((len(v) for v in per.values()), default=0)
    if k < 2:
        return None
    n = len(per)
    return {
        "k": k,
        "mean": sum(sum(v) / len(v) for v in per.values()) / n,
        "pass_at_k": sum(1 for v in per.values() if any(v)) / n,
        "pass_pow_k": sum(1 for v in per.values() if all(v) and len(v) == k) / n,
    }


def human(n: int) -> str:
    """Token counts as 1.2k / 3.4M."""
    return f"{n / 1e6:.1f}M" if n >= 1_000_000 else f"{n / 1e3:.1f}k" if n >= 1000 else str(n)


def _cell(v: Any) -> str:
    return str(v).replace("|", "\\|").replace("\n", " ")


def _flat(params: dict[str, Any], prefix: str = "") -> list[tuple[str, Any]]:
    out: list[tuple[str, Any]] = []
    for k, v in params.items():
        key = f"{prefix}{k}"
        if isinstance(v, dict) and v:
            out += _flat(v, key + ".")
        else:
            out.append((key, v))
    return out


SETUP_OUTCOMES = ("setup_error", "setup_failed")


def _setup_errors(rows: list[TaskRow]) -> list[str]:
    bad = sorted((r for r in rows if r.outcome in SETUP_OUTCOMES), key=lambda r: (r.task_id, r.trial))
    if not bad:
        return []
    return ["- Setup errors: " + ", ".join(f"{r.task_id}#{r.trial} ({r.error or r.outcome})" for r in bad)]


def render_summary(info: RunInfo, rows: list[TaskRow]) -> str:
    t = totals(rows)
    ts = trial_stats(rows)
    lines = [
        f"# {info.benchmark} run {info.run_id}",
        "",
        f"- Status: {info.status}",
        f"- Date: {info.date}",
        f"- Model: {info.model}",
        f"- jllm commit: {info.commit}",
        f"- {info.label}: {t.passed}/{t.tasks} ({t.pass_rate:.1%})",
        *(
            [
                f"- Mean {info.label.lower()} over {ts['k']:.0f} trials: {ts['mean']:.1%}",
                f"- pass@{ts['k']:.0f}: {ts['pass_at_k']:.1%}; pass^{ts['k']:.0f}: {ts['pass_pow_k']:.1%}",
            ]
            if ts
            else []
        ),
        f"- Duration: {fmt_duration(info.duration_s)} (wall clock)",
        f"- Cost: {t.cost_usd:.4f} USD ({t.cost_per_task:.4f} per task)",
        f"- Tokens: {t.tokens} total, {t.tokens_per_task} per task (input {t.tokens_in}, output {t.tokens_out}, cache read {t.cache_read}, cache write {t.cache_write})",
        f"- Over a cap (scored as failed): {t.over_cap}",
        f"- Not scored (errors): {t.errors}",
        *_setup_errors(rows),
        "",
        "## Parameters",
        "",
        "| Parameter | Value |",
        "|---|---|",
    ]
    lines += [f"| {_cell(k)} | {_cell(v)} |" for k, v in sorted(_flat(info.params))]
    lines += [
        "",
        "## Tasks",
        "",
        "| Task | Result | Outcome | Turns | Cost USD | Duration s | Patch | Denied | Note |",
        "|---|---|---|---|---|---|---|---|---|",
    ]
    yes, no = LABELS.get(info.label, LABELS["Passed"])
    many = bool(ts)
    for r in sorted(rows, key=lambda r: (r.task_id, r.trial)):
        result = "error" if r.passed is None else (yes if r.counted_pass else no)
        note = "; ".join([*r.over_cap, *([r.error] if r.error else [])])
        patch = "" if r.patch_bytes is None else f"{r.patch_bytes} B / {r.patch_files} files"
        name = f"{r.task_id}#{r.trial}" if many else r.task_id
        lines.append(
            f"| {_cell(name)} | {result} | {_cell(r.outcome)} | {r.turns} | {r.cost_usd:.4f} "
            f"| {r.duration_ms / 1000:.0f} | {patch} | {r.denied} | {_cell(note)} |"
        )
    return "\n".join(lines) + "\n"


def index_row(info: RunInfo, rows: list[TaskRow]) -> str:
    t = totals(rows)
    return (
        f"| {info.date[:10]} | [{_cell(info.run_id)}]({info.run_id}/summary.md) | {_cell(info.model)} "
        f"| {_cell(info.status)} | {t.passed}/{t.tasks} | {t.pass_rate:.1%} | {t.cost_usd:.2f} | {t.cost_per_task:.4f} | {human(t.tokens)} | {human(t.tokens_per_task)} | {fmt_duration(info.duration_s)} | {_cell(info.commit[:12])} |"
    )


_BATCH_ID = re.compile(r"^(.+)-b\d+$")  # a batch run id: <stamp>-bNN
_ROW_ID = re.compile(r"^\| [^|]*\| \[([^\]]+)\]\(")


def _field(text: str, pattern: str) -> re.Match[str] | None:
    return re.search(pattern, text, re.MULTILINE)


def _row_id(line: str) -> str | None:
    m = _ROW_ID.match(line)
    return m[1] if m else None


def _usage_tokens(run: Path) -> int | None:
    """Tokens of a run folder summed from the ``usage`` of its ``jllm-result.json`` files; None without any."""
    total, found = 0, False
    for f in run.glob("trial-*/instances/*/jllm-result.json"):
        try:
            u = json.loads(f.read_text(encoding="utf-8")).get("usage") or {}
        except (OSError, ValueError):
            continue
        total += sum(int(u.get(k) or 0) for k in ("input", "output", "cacheRead", "cacheCreation"))
        found = True
    return total if found else None


def aggregate_batches(bench: Path, stamp: str) -> dict | None:
    """Raw aggregate of all the batches ``<stamp>-bNN`` found on disk (read from their summary.md), or None."""
    batches = sorted(bench.glob(f"{stamp}-b[0-9]*/summary.md"))
    passed = tasks = 0
    has_tokens = False
    cost = 0.0
    tok = 0
    dates: list[str] = []
    models: dict[str, None] = {}
    commits: dict[str, None] = {}
    not_final: dict[str, None] = {}
    for p in batches:
        t = p.read_text(encoding="utf-8")
        m = _field(t, r"^- (?:Passed|Resolved|Patch): (\d+)/(\d+)")
        if not m:
            not_final["running"] = None
            continue
        passed, tasks = passed + int(m[1]), tasks + int(m[2])
        if c := _field(t, r"^- Cost: ([\d.]+) USD"):
            cost += float(c[1])
        if k := _field(t, r"^- Tokens: (\d+) total"):
            tok += int(k[1])
            has_tokens = True
        elif (n := _usage_tokens(p.parent)) is not None:  # a summary from before the Tokens line
            tok += n
            has_tokens = True
        if d := _field(t, r"^- Date: (\S+)"):
            dates.append(d[1][:10])
        if mo := _field(t, r"^- Model: (.+)$"):
            models[mo[1].strip()] = None
        if co := _field(t, r"^- jllm commit: (\S+)"):
            commits[co[1][:12]] = None
        if (s := _field(t, r"^- Status: (.+)$")) and not s[1].startswith("final"):
            not_final[s[1].strip()] = None
    if not tasks:
        return None
    total = bench / f"{stamp}-total.md"
    return {
        "date": min(dates) if dates else "", "run": stamp, "batches": len(batches), "model": ", ".join(models),
        "status": "final" if not not_final else "incomplete (" + "; ".join(not_final) + ")",
        "passed": passed, "total": tasks, "cost_usd": cost, "tokens": tok if has_tokens else None, "commits": list(commits),
        "link": total.name if total.is_file() else f"{batches[0].parent.name}/summary.md",
    }


def _collapsed_row(bench: Path, stamp: str) -> str | None:
    """One index row for all the batches ``<stamp>-bNN`` found on disk, or None."""
    a = aggregate_batches(bench, stamp)
    if a is None:
        return None
    n, tasks, tok = a["passed"], a["total"], a["tokens"]
    return (
        f"| {a['date']} | [{_cell(stamp)}]({a['link']}) ({a['batches']} batches) | {_cell(a['model'])} "
        f"| {_cell(a['status'])} | {n}/{tasks} | {n / tasks:.1%} | {a['cost_usd']:.2f} | {a['cost_usd'] / tasks:.4f} "
        f"| {human(tok) if tok is not None else '-'} | {human(tok // tasks) if tok is not None else '-'} | - | {_cell(', '.join(a['commits']))} |"
    )


def _with_token_cells(line: str) -> str:
    """A row of an index written before the Tokens / Duration columns: add empty cells before the commit."""
    cells = line.split(" | ")
    if len(cells) == 9:
        cells = cells[:8] + ["-", "-", cells[8]]
    if len(cells) == 11:
        cells = cells[:10] + ["-", cells[10]]
    return " | ".join(cells)


def _upsert_index(index: Path, benchmark: str, marker: str, stamp: str | None, row: str | None) -> None:
    """Rewrites ``index``: drops the row of ``marker``, collapses the batch rows (``<stamp>-bNN``) into one row per stamp, adds ``row``; newest first."""
    stamps: dict[str, None] = {stamp: None} if stamp else {}
    kept: list[str] = []
    if index.is_file():
        for line in index.read_text(encoding="utf-8").splitlines():
            if line.startswith("| ") and "](" in line and marker not in line:
                rid = _row_id(line)
                if rid and (b := _BATCH_ID.match(rid)):
                    stamps[b[1]] = None  # legacy per-batch row: collapsed below
                else:
                    kept.append(_with_token_cells(line))
    existing = [line for line in kept if _row_id(line) not in stamps]
    for st in stamps:
        if collapsed := _collapsed_row(index.parent, st):
            existing.append(collapsed)
    if row:
        existing.append(row)
    existing.sort(key=lambda line: (line.split("|")[1].strip(), line), reverse=True)
    index.parent.mkdir(parents=True, exist_ok=True)
    index.write_text(f"# {benchmark} runs\n\n" + INDEX_HEADER + "\n".join(existing) + "\n", encoding="utf-8", newline="\n")


def update_index(index: Path, info: RunInfo, rows: list[TaskRow]) -> None:
    """Inserts or replaces the row of the single run ``info.run_id`` (not a batch: see ``finish_batches``)."""
    _upsert_index(index, info.benchmark, f"[{info.run_id}](", None, index_row(info, rows))


def finish_batches(bench: Path, benchmark: str, stamp: str) -> None:
    """Writes the one collapsed row of the batches ``<stamp>-bNN`` into ``bench/index.md``: call it when all the batches are done."""
    _upsert_index(bench / "index.md", benchmark, f"[{stamp}](", stamp, None)


def write_summary(results: Path, info: RunInfo, rows: list[TaskRow]) -> Path:
    """Writes ``<results>/<benchmark>/<run_id>/summary.md``; returns it.

    A batch (``<stamp>-bNN``) writes nothing else: the indexes and ``results.json`` are written only when the whole run is
    finished (``mainindex.record_run``). A single run (fake ones excepted) is finished here.
    """
    bench = results / info.benchmark
    summary = bench / info.run_id / "summary.md"
    summary.parent.mkdir(parents=True, exist_ok=True)
    summary.write_text(render_summary(info, rows), encoding="utf-8", newline="\n")
    if not info.fake and not _BATCH_ID.match(info.run_id):
        update_index(bench / "index.md", info, rows)
        from .mainindex import write_main_index  # the collapsed result of every harness, under eval/

        from .mainindex import append_result

        write_main_index(results)
        t = totals(rows)
        append_result(results, info.benchmark, {
            "date": info.date[:10], "run": info.run_id, "model": info.model, "status": info.status, "passed": t.passed,
            "total": t.tasks, "cost_usd": t.cost_usd, "tokens": t.tokens, "commits": [info.commit[:12]] if info.commit else [],
        })
    return summary
