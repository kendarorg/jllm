"""jllm-harness-bench: software-engineering tasks of Qihoo360/harness-bench with the unchanged jllm harness.

One container per task trial (agent), then upstream's grader image on the final workspace. Works against a remote Docker daemon.

Exit codes: 0 ok; 1 failed (a task not scored); 2 bad options; 3 trials left unfinished; 75 provider usage limit or quota
(resume later); 130 interrupted.
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field, replace
from datetime import datetime
from pathlib import Path
from typing import Any

from jllm_eval_common.budget import Limits, RunBudget
from jllm_eval_common.mainindex import record_run
from jllm_eval_common.report import RunInfo, TaskRow, aggregate_batches, write_summary
from jllm_eval_common.runinfo import (
    git_commit,
    pricing_from_env,
    repo_root,
    results_dir,
)

from . import containers as ct
from . import images, mini, plan, trial
from . import opencode as oc
from .build import ensure_jar
from .tasks import DEFAULT_DOMAIN, Task, load_tasks, select

UPSTREAM = repo_root(Path(__file__)) / ".downloaded-libs" / "harness-bench"
BENCH = "harness-bench"
EXIT_OK, EXIT_FAILED, EXIT_BAD, EXIT_UNFINISHED, EXIT_USAGE_LIMIT, EXIT_INTERRUPTED = 0, 1, 2, 3, 75, 130
DEFAULT_MAX_TURNS = 50
DEFAULT_TIMEOUT_CAP = 7200

# options that fix the result of a run: a resume may repeat them but not change them (value kept in the run spec)
RESUME_FIXED = (
    "domain", "trials", "agent", "opencode_version", "provider", "model", "base_url", "thinking", "max_turns", "timeout",
    "memory", "cpus", "xmx", "max_task_cost", "max_run_cost",
)

Unit = tuple[int, str]  # (trial, task id)


def parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(prog="jllm-harness-bench", description=__doc__)
    ap.add_argument("--list", action="store_true", help="print the selected task ids and exit")
    ap.add_argument("--domain", help=f"task domain, default {DEFAULT_DOMAIN!r}")
    ap.add_argument("--id", action="append", help="task id (repeatable)")
    ap.add_argument("--limit", type=int, help="the first N tasks (sorted by id)")
    ap.add_argument("--all", action="store_true", help="every selected task, in batches of --batch-size")
    ap.add_argument("--batch-size", type=int, help=f"tasks per batch with --all, default {plan.DEFAULT_BATCH_SIZE}; 0 = one run")
    ap.add_argument("--trials", type=int, help=f"runs per task, default {plan.DEFAULT_TRIALS} (fake runs: 1)")
    ap.add_argument("--yes", action="store_true", help=f"no questions; allows more than {plan.MAX_TASKS_WITHOUT_YES} tasks")
    ap.add_argument("--upstream", type=Path, default=UPSTREAM)
    ap.add_argument("--run-id")
    ap.add_argument("--resume", metavar="RUN_ID", help="run only the unfinished tasks and trials of a run, with its parameters")
    ap.add_argument("--fake", action="store_true", help="no model: canned reply, scored (an untouched workspace scores 0)")
    ap.add_argument("--agent", choices=("jllm", "opencode", "mini"), help="the agent in the container (same tasks, prompt, grader); default jllm")
    ap.add_argument("--opencode-version", help=f"opencode release for --agent opencode, default {oc.DEFAULT_VERSION}")
    ap.add_argument("--provider")
    ap.add_argument("--model")
    ap.add_argument("--base-url")
    ap.add_argument("--thinking", choices=("minimal", "low", "medium", "high"))
    ap.add_argument("--max-turns", type=int, help=f"model calls per user turn, default {DEFAULT_MAX_TURNS}")
    ap.add_argument("--timeout", type=int, help="seconds per task; default: the task's own timeout_sec")
    ap.add_argument("--max-task-cost", type=float, help="opt-in cap; the run is then marked capped, never a benchmark result")
    ap.add_argument("--max-run-cost", type=float, help="opt-in cap; the run is then marked capped, never a benchmark result")
    ap.add_argument("--workers", type=int, help=f"task containers in parallel, default {plan.DEFAULT_WORKERS} (asked on a terminal)")
    ap.add_argument("--score-workers", type=int, help=f"grader containers in parallel, default min({plan.DEFAULT_SCORE_WORKERS}, workers proposal)")
    ap.add_argument("--memory")
    ap.add_argument("--cpus", type=float)
    ap.add_argument("--xmx")
    return ap


@dataclass
class Shared:
    """State shared by the batches of one invocation: the caps, the stop flag and the usage-limit hits."""

    budget: RunBudget
    stop: threading.Event = field(default_factory=threading.Event)
    usage: list[str] = field(default_factory=list)


@dataclass
class Ctx:
    spec: dict[str, Any]
    env: trial.Env
    tasks: dict[str, Task]
    workers: int
    shared: Shared
    model: str
    params: dict[str, Any]
    capped: bool


def upstream_commit(up: Path) -> str:
    return subprocess.run(["git", "-C", str(up), "rev-parse", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()


def row_of(r: trial.TrialResult, trial_no: int) -> TaskRow:
    u = r.cli.usage
    return TaskRow(r.task_id, r.passed, r.cli.outcome if r.error is None else "infrastructure_error", r.cli.turns, r.cli.cost_usd,
                   r.cli.duration_ms, (), r.error or r.cli.error, trial_no, r.cli.denied_count, None, None, u.input, u.output,
                   u.cache_read, u.cache_creation)


def all_units(spec: dict[str, Any]) -> list[Unit]:
    return [(t, tid) for t in range(1, spec["trials"] + 1) for tid in spec["task_ids"]]


def plan_batches(spec: dict[str, Any], stamp: str) -> list[tuple[str, list[Unit]]]:
    """Batch ``k`` is run ``<stamp>-bNN``: ``batch_size`` tasks with all their trials."""
    size, ids = spec["batch_size"], spec["task_ids"]
    return [
        (f"{stamp}-b{n:02d}", [(t, tid) for tid in ids[i:i + size] for t in range(1, spec["trials"] + 1)])
        for n, i in enumerate(range(0, len(ids), size), start=1)
    ]


def load_rows(path: Path) -> list[TaskRow]:
    return [TaskRow(**{**r, "over_cap": tuple(r.get("over_cap", ()))}) for r in json.loads(path.read_text(encoding="utf-8"))["rows"]]


def run_leaf(ctx: Ctx, run_id: str, units: list[Unit]) -> tuple[list[TaskRow], int]:
    """One run folder: the units not yet recorded, one row per unit, a summary. Returns (rows, unfinished)."""
    run_dir = results_dir() / BENCH / run_id
    path = run_dir / "run.json"
    rows = load_rows(path) if path.is_file() else []
    done = {(r.trial, r.task_id) for r in rows}
    todo = [u for u in units if u not in done]
    lock = threading.Lock()
    started = time.monotonic()
    print(f"{run_id}: {len(todo)} of {len(units)} trial(s) to run, {ctx.workers} worker(s)", flush=True)

    def save() -> None:
        run_dir.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({"spec": ctx.spec, "units": units, "rows": [r.__dict__ for r in rows]}, default=list, indent=1),
                        encoding="utf-8")

    def one(u: Unit) -> None:
        trial_no, task_id = u
        if ctx.shared.stop.is_set():
            return
        r = trial.run_task(ctx.env, ctx.tasks[task_id], run_dir / "tasks" / task_id / f"trial-{trial_no}", trial_no)
        if trial.is_usage_limit(r.cli, r.stderr):
            with lock:
                ctx.shared.usage.append(f"{task_id}#{trial_no}")
                ctx.shared.stop.set()
            return
        row = row_of(r, trial_no)
        with lock:
            over = ctx.shared.budget.record(task_id, r.cli)
            if over:
                row = replace(row, over_cap=tuple(over))
            rows.append(row)
            save()
            if ctx.shared.budget.exhausted:
                ctx.shared.stop.set()
        print(f"{run_id} {task_id}#{trial_no}: {'PASS' if row.passed else 'fail' if row.passed is False else 'ERROR'} "
              f"score={r.score} outcome={row.outcome}" + (f" ({row.error})" if row.error else ""), flush=True)

    with lock:
        save()
    with ThreadPoolExecutor(max_workers=ctx.workers) as pool:
        list(pool.map(one, todo))
    recorded = {(r.trial, r.task_id) for r in rows}
    unfinished = len([u for u in units if u not in recorded])
    info = RunInfo(BENCH, run_id, datetime.now().isoformat(timespec="seconds"), ctx.model, git_commit(),
                   {**ctx.params, "tasks": len({tid for _, tid in units}), "trials": ctx.spec["trials"]},
                   unfinished=unfinished, capped=ctx.capped, fake=ctx.spec["fake"], duration_s=int(time.monotonic() - started))
    write_summary(results_dir(), info, sorted(rows, key=lambda r: (r.task_id, r.trial)))
    return rows, unfinished


def write_total(stamp: str) -> None:
    bench = results_dir() / BENCH
    a = aggregate_batches(bench, stamp)
    if a is None:
        return
    lines = [
        f"# {BENCH} run {stamp}: all batches", "",
        f"- Batches: {a['batches']}", f"- Status: {a['status']}", f"- Passed: {a['passed']}/{a['total']}",
        f"- Cost: {a['cost_usd']:.4f} USD", f"- Model: {a['model']}", "",
        "Per batch: " + ", ".join(f"[{p.parent.name}]({p.parent.name}/summary.md)" for p in sorted(bench.glob(f"{stamp}-b[0-9]*/summary.md"))),
    ]
    (bench / f"{stamp}-total.md").write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")


def run_batched(ctx: Ctx, stamp: str) -> tuple[list[TaskRow], int, list[str]]:
    """Runs the batches in turn; a batch that raises is retried once, then listed. Returns (rows, unfinished, failed batches)."""
    parent = results_dir() / BENCH / stamp / "run.json"
    if parent.is_file():
        batches = [(b["run"], [tuple(u) for u in b["units"]]) for b in json.loads(parent.read_text(encoding="utf-8"))["batches"]]
    else:
        batches = plan_batches(ctx.spec, stamp)
        parent.parent.mkdir(parents=True, exist_ok=True)
        parent.write_text(json.dumps({"spec": ctx.spec, "batches": [{"run": r, "units": u} for r, u in batches]}, indent=1),
                          encoding="utf-8")
    print(f"{stamp}: {len(batches)} batch(es) of up to {ctx.spec['batch_size']} task(s)", flush=True)
    rows: list[TaskRow] = []
    unfinished, failed = 0, []
    for run_id, units in batches:
        if ctx.shared.stop.is_set():
            unfinished += len(units)
            continue
        result = None
        for attempt in (1, 2):
            try:
                result = run_leaf(ctx, run_id, units)
                break
            except Exception as e:  # noqa: BLE001 - batch boundary: a failed batch is retried once, then listed
                print(f"{run_id}: attempt {attempt} failed: {e}", file=sys.stderr, flush=True)
        if result is None:
            failed.append(run_id)
            unfinished += len(units)
            continue
        rows += result[0]
        unfinished += result[1]
    if not failed and not unfinished:
        write_total(stamp)
        record_run(results_dir(), BENCH, stamp)
    return rows, unfinished, failed


def exit_code(usage: bool, unfinished: int, rows: list[TaskRow]) -> int:
    if usage:
        return EXIT_USAGE_LIMIT
    if unfinished:
        return EXIT_UNFINISHED
    return EXIT_FAILED if any(r.passed is None for r in rows) else EXIT_OK


def resume_conflicts(a: argparse.Namespace, spec: dict[str, Any]) -> list[str]:
    bad = [f"--{k.replace('_', '-')}" for k in RESUME_FIXED if getattr(a, k) is not None and getattr(a, k) != spec.get(k)]
    if a.fake and not spec["fake"]:
        bad.append("--fake")
    if a.id and list(a.id) != spec["task_ids"]:
        bad.append("--id")
    if a.limit is not None and a.limit != len(spec["task_ids"]):
        bad.append("--limit")
    if a.all and not spec["batch_size"]:
        bad.append("--all")
    return bad


def new_spec(a: argparse.Namespace, catalog: list[Task], is_inter: bool) -> dict[str, Any]:
    domain = a.domain or DEFAULT_DOMAIN
    pool = select(catalog, domain=domain)
    n = plan.decide_tasks(ids=a.id, limit=a.limit, take_all=a.all, available=len(pool), yes=a.yes, is_interactive=is_inter)
    chosen = select(catalog, domain=domain, ids=a.id) if a.id else pool[:n]
    if len(chosen) < n:
        raise plan.PlanError(f"only {len(pool)} runnable task(s) in {domain!r}")
    return {
        "domain": domain,
        "task_ids": [t.task_id for t in chosen],
        "trials": plan.decide_trials(trials=a.trials, fake=a.fake, is_interactive=is_inter),
        "agent": a.agent or "jllm",
        "opencode_version": a.opencode_version or oc.DEFAULT_VERSION,
        "provider": None if a.fake else a.provider,
        "model": None if a.fake else a.model,
        "base_url": a.base_url,
        "thinking": a.thinking,
        "max_turns": DEFAULT_MAX_TURNS if a.max_turns is None else a.max_turns,
        "timeout": a.timeout,
        "memory": a.memory or "4g",
        "cpus": 2.0 if a.cpus is None else a.cpus,
        "xmx": a.xmx or "1g",
        "max_task_cost": a.max_task_cost,
        "max_run_cost": a.max_run_cost,
        "fake": a.fake,
        "batch_size": (plan.DEFAULT_BATCH_SIZE if a.batch_size is None else a.batch_size) if a.all else 0,
    }


def main(argv: list[str] | None = None) -> int:
    a = parser().parse_args(argv)
    try:
        catalog = load_tasks(a.upstream)
    except (OSError, ValueError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return EXIT_BAD
    if a.list:
        try:
            tasks = select(catalog, domain=a.domain or DEFAULT_DOMAIN, ids=a.id, limit=a.limit)
        except ValueError as e:
            print(f"ERROR: {e}", file=sys.stderr)
            return EXIT_BAD
        print("\n".join(t.task_id for t in tasks))
        return EXIT_OK

    bench = results_dir() / BENCH
    is_inter = plan.interactive(a.yes)
    try:
        if a.resume:
            run_id = a.resume
            saved = bench / run_id / "run.json"
            if not saved.is_file():
                raise plan.PlanError(f"no run to resume: {saved}")
            spec = json.loads(saved.read_text(encoding="utf-8"))["spec"]
            if bad := resume_conflicts(a, spec):
                raise plan.PlanError("a resume keeps the original parameters; differing: " + "; ".join(bad))
        else:
            if not a.fake and not (a.provider and a.model):
                raise plan.PlanError("--provider and --model are required (there is no default model)")
            spec = new_spec(a, catalog, is_inter)
            run_id = a.run_id or datetime.now().strftime("%Y%m%d-%H%M%S")
    except (plan.PlanError, ValueError, OSError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return EXIT_BAD

    key_names = [] if spec["fake"] else ct.key_env_names(spec["provider"])
    keys = {n: os.environ[n] for n in key_names if n in os.environ}
    if key_names and not keys:
        print(f"ERROR: set {key_names[0]} in the environment", file=sys.stderr)
        return EXIT_BAD

    try:
        client = ct.connect()
        size = ct.daemon_size(client)
        proposal = ct.propose_workers(size["ncpu"], size["mem_total"])
        workers = plan.decide_workers(workers=a.workers, proposal=proposal, is_interactive=is_inter)
    except (plan.PlanError, ct.ContainerError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return EXIT_BAD
    score_workers = a.score_workers or min(plan.DEFAULT_SCORE_WORKERS, proposal)
    suffix = f" [{spec['agent']}]" if spec["agent"] != "jllm" else ""
    model = "fake" if spec["fake"] else f"{spec['provider']}/{spec['model']}{suffix}"
    price = pricing_from_env()
    caps = "none"
    if spec["max_task_cost"] or spec["max_run_cost"]:
        caps = f"task {spec['max_task_cost']} USD, run {spec['max_run_cost']} USD: marked capped, not a benchmark result"
    print(
        "\n".join([
            f"run {run_id}" + (" (resume)" if a.resume else ""),
            f"  domain:     {spec['domain']}",
            f"  tasks:      {len(spec['task_ids'])}: {', '.join(spec['task_ids'])}",
            f"  trials:     {spec['trials']}",
            f"  model:      {model}   thinking: {spec['thinking'] or 'provider default'}",
            f"  max turns:  {spec['max_turns']}   timeout: {spec['timeout'] or 'task'} s   workers: {workers}   score workers: {score_workers}",
            "  batches:    " + (f"of up to {spec['batch_size']} task(s)" if spec["batch_size"] else "none (one run)"),
            "  web:        off   isolated: no (open network)",
            f"  cost caps:  {caps}",
            f"  estimate:   {plan.estimate(len(all_units(spec)), spec['max_turns'], price, model, bench, spec['fake'])}",
        ]),
        flush=True,
    )
    if is_inter and not plan.confirm():
        print("Not started.")
        return EXIT_FAILED

    try:
        jar = ensure_jar() if spec["agent"] == "jllm" else Path("unused")
        oc_tar, oc_sha = b"", None
        if spec["agent"] == "opencode":
            oc_tar, oc_sha = oc.ensure_binary(repo_root(Path(__file__)) / ".downloaded-libs" / "opencode-cache", spec["opencode_version"])
        commit = upstream_commit(a.upstream)
        jre = ct.ensure_jre(repo_root(Path(__file__)) / ".downloaded-libs" / "jre-cache") if spec["agent"] == "jllm" else None
        env = trial.Env(
            client=client, jar=jar, jre=jre,
            agent_image=mini.ensure_mini_image(client) if spec["agent"] == "mini" else images.ensure_agent_image(client),
            grader_image=images.ensure_grader_image(client, a.upstream, commit),
            upstream=a.upstream, upstream_commit=commit, keys=keys, provider=spec["provider"], model=spec["model"],
            base_url=spec["base_url"], thinking=spec["thinking"], max_turns=spec["max_turns"], timeout=spec["timeout"],
            memory=spec["memory"], cpus=spec["cpus"], xmx=spec["xmx"], fake=spec["fake"], pricing=price,
            run_tag=run_id.replace(":", "-"), agent=spec["agent"], oc_tar=oc_tar,
            score_sem=threading.Semaphore(score_workers),
        )
    except (FileNotFoundError, OSError, ct.ContainerError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return EXIT_FAILED

    params = {
        "upstream": commit, "domain": spec["domain"], "max_turns": spec["max_turns"], "timeout": spec["timeout"] or "task",
        "workers": workers, "score_workers": score_workers, "memory": spec["memory"], "cpus": spec["cpus"], "xmx": spec["xmx"],
        "isolated": False, "agent": spec["agent"], "web": "off", "batch_size": spec["batch_size"],
        **({"opencode_sha256": oc_sha} if oc_sha else {}),
    }
    ctx = Ctx(spec, env, {t.task_id: t for t in catalog}, workers,
              Shared(RunBudget(Limits(spec["max_turns"], spec["timeout"] or DEFAULT_TIMEOUT_CAP, spec["max_task_cost"], spec["max_run_cost"]))),
              model, params, bool(spec["max_task_cost"] or spec["max_run_cost"]))
    t0 = time.monotonic()
    try:
        if spec["batch_size"]:
            rows, unfinished, failed = run_batched(ctx, run_id)
        else:
            rows, unfinished = run_leaf(ctx, run_id, all_units(spec))
            failed = []
    except KeyboardInterrupt:
        ctx.shared.stop.set()
        for c in list(trial.ACTIVE):
            try:
                c.remove()
            except ct.ContainerError:
                pass
        print(f"\ninterrupted. Resume with: jllm-harness-bench --resume {run_id}")
        return EXIT_INTERRUPTED

    print(f"duration {int(time.monotonic() - t0)} s")
    if ctx.shared.usage:
        print(f"usage limit or quota reached at {', '.join(ctx.shared.usage)}; run stopped")
    if failed:
        print(f"failed batches (after one retry): {', '.join(failed)}")
    if unfinished:
        print(f"run is incomplete ({unfinished} unfinished). Resume with: jllm-harness-bench --resume {run_id}")
    return exit_code(bool(ctx.shared.usage), unfinished, rows)


if __name__ == "__main__":
    sys.exit(main())
