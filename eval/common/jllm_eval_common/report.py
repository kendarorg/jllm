"""Markdown summary of one benchmark run and the history index of all runs of a benchmark.

Layout under ``eval/results/``::

    <benchmark>/index.md              one row per run, newest first (upserted by run id)
    <benchmark>/<run_id>/summary.md   parameters, totals and one row per task
"""

from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

INDEX_HEADER = (
    "| Date | Run | Model | Status | Passed | Pass rate | Cost USD | Cost/task | jllm commit |\n"
    "|---|---|---|---|---|---|---|---|---|\n"
)

# Headline label of the result column -> the words of a pass and of a fail in the task table.
LABELS: dict[str, tuple[str, str]] = {
    "Passed": ("pass", "fail"),
    "Patch": ("patch", "empty"),  # before scoring: a non-empty patch is not a pass
    "Resolved": ("resolved", "unresolved"),
}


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
        f"- Cost: {t.cost_usd:.4f} USD ({t.cost_per_task:.4f} per task)",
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
        f"| {_cell(info.status)} | {t.passed}/{t.tasks} | {t.pass_rate:.1%} | {t.cost_usd:.2f} | {t.cost_per_task:.4f} | {_cell(info.commit[:12])} |"
    )


def update_index(index: Path, info: RunInfo, rows: list[TaskRow]) -> None:
    """Inserts or replaces the row of ``info.run_id``; rows stay sorted newest first."""
    marker = f"[{info.run_id}]("
    existing: list[str] = []
    if index.is_file():
        for line in index.read_text(encoding="utf-8").splitlines():
            if line.startswith("| ") and "](" in line and marker not in line:
                existing.append(line)
    existing.append(index_row(info, rows))
    existing.sort(key=lambda line: (line.split("|")[1].strip(), line), reverse=True)
    index.parent.mkdir(parents=True, exist_ok=True)
    index.write_text(
        f"# {info.benchmark} runs\n\n" + INDEX_HEADER + "\n".join(existing) + "\n", encoding="utf-8", newline="\n"
    )


def write_summary(results: Path, info: RunInfo, rows: list[TaskRow]) -> Path:
    """Writes ``<results>/<benchmark>/<run_id>/summary.md`` and updates the benchmark index (fake runs are not indexed); returns the summary."""
    bench = results / info.benchmark
    summary = bench / info.run_id / "summary.md"
    summary.parent.mkdir(parents=True, exist_ok=True)
    summary.write_text(render_summary(info, rows), encoding="utf-8", newline="\n")
    if not info.fake:
        update_index(bench / "index.md", info, rows)
    return summary
