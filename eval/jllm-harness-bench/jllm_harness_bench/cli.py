"""jllm-harness-bench: software-engineering tasks of Qihoo360/harness-bench with the unchanged jllm harness.

One container per task (agent), then upstream's grader image on the final workspace. Works against a remote Docker daemon.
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
from datetime import datetime
from pathlib import Path

from jllm_eval_common.budget import Limits, RunBudget
from jllm_eval_common.report import RunInfo, TaskRow, write_summary
from jllm_eval_common.runinfo import git_commit, pricing_from_env, repo_root, results_dir

from . import containers as ct
from .build import ensure_jar
from . import images, mini, opencode as oc, trial
from .tasks import DEFAULT_DOMAIN, load_tasks, select

UPSTREAM = repo_root(Path(__file__)) / ".downloaded-libs" / "harness-bench"
BENCH = "harness-bench"
EXIT_OK, EXIT_FAILED, EXIT_BAD, EXIT_UNFINISHED, EXIT_INTERRUPTED = 0, 1, 2, 3, 130


def parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(prog="jllm-harness-bench", description=__doc__)
    ap.add_argument("--list", action="store_true", help="print the selected task ids and exit")
    ap.add_argument("--domain", default=DEFAULT_DOMAIN)
    ap.add_argument("--id", action="append", help="task id (repeatable)")
    ap.add_argument("--limit", type=int, help="the first N tasks (sorted by id)")
    ap.add_argument("--all", action="store_true", help="all selected tasks (a run never takes all by default)")
    ap.add_argument("--upstream", type=Path, default=UPSTREAM)
    ap.add_argument("--run-id")
    ap.add_argument("--resume", metavar="RUN_ID", help="run only the unfinished tasks of a run")
    ap.add_argument("--fake", action="store_true", help="no model: canned reply, scored (an untouched workspace scores 0)")
    ap.add_argument("--agent", choices=("jllm", "opencode", "mini"), default="jllm", help="the agent in the container (same tasks, prompt, grader)")
    ap.add_argument("--opencode-version", default=oc.DEFAULT_VERSION)
    ap.add_argument("--provider")
    ap.add_argument("--model")
    ap.add_argument("--base-url")
    ap.add_argument("--thinking", choices=("minimal", "low", "medium", "high"))
    ap.add_argument("--max-turns", type=int, default=50)
    ap.add_argument("--timeout", type=int, help="seconds per task; default: the task's own timeout_sec")
    ap.add_argument("--max-task-cost", type=float, help="opt-in cap; the run is then marked capped, never a benchmark result")
    ap.add_argument("--max-run-cost", type=float, help="opt-in cap; the run is then marked capped, never a benchmark result")
    ap.add_argument("--workers", type=int, default=2)
    ap.add_argument("--memory", default="4g")
    ap.add_argument("--cpus", type=float, default=2.0)
    ap.add_argument("--xmx", default="1g")
    return ap


def upstream_commit(up: Path) -> str:
    return subprocess.run(["git", "-C", str(up), "rev-parse", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()


def row_of(r: trial.TrialResult, limits: Limits) -> TaskRow:
    u = r.cli.usage
    return TaskRow(r.task_id, r.passed, r.cli.outcome if r.error is None else "infrastructure_error", r.cli.turns, r.cli.cost_usd,
                   r.cli.duration_ms, (), r.error or r.cli.error, 1, r.cli.denied_count, None, None, u.input, u.output, u.cache_read,
                   u.cache_creation)


def main(argv: list[str] | None = None) -> int:
    a = parser().parse_args(argv)
    try:
        tasks = select(load_tasks(a.upstream), domain=a.domain, ids=a.id, limit=a.limit)
    except (ValueError, OSError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return EXIT_BAD
    if a.list:
        print("\n".join(t.task_id for t in tasks))
        return EXIT_OK
    if not (a.id or a.limit or a.all or a.resume):
        print("ERROR: give --limit N, --id ID or --all (a run never takes all tasks by default)", file=sys.stderr)
        return EXIT_BAD
    if not a.fake and not (a.provider and a.model):
        print("ERROR: --provider and --model are required (there is no default model)", file=sys.stderr)
        return EXIT_BAD
    keys = {n: os.environ[n] for n in ct.key_env_names(a.provider) if n in os.environ}
    if not a.fake and ct.key_env_names(a.provider) and not keys:
        print(f"ERROR: set {ct.key_env_names(a.provider)[0]} in the environment", file=sys.stderr)
        return EXIT_BAD

    run_id = a.resume or a.run_id or datetime.now().strftime("%Y%m%d-%H%M%S")
    run_dir = results_dir() / BENCH / run_id
    done: dict[str, TaskRow] = {}
    state = run_dir / "rows.json"
    if a.resume and state.is_file():
        done = {r["task_id"]: TaskRow(**{**r, "over_cap": tuple(r.get("over_cap", ()))}) for r in json.loads(state.read_text())}
    todo = [t for t in tasks if t.task_id not in done]

    limits = Limits(a.max_turns, a.timeout or 7200, a.max_task_cost, a.max_run_cost)
    budget = RunBudget(limits)
    oc_tar, oc_sha = b"", None
    try:
        jar = ensure_jar() if a.agent == "jllm" else Path("unused")
        if a.agent == "opencode":
            oc_tar, oc_sha = oc.ensure_binary(repo_root(Path(__file__)) / ".downloaded-libs" / "opencode-cache", a.opencode_version)
    except (FileNotFoundError, OSError, ct.ContainerError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return EXIT_FAILED
    client = ct.connect()
    commit = upstream_commit(a.upstream)
    print(f"{len(todo)} task(s), run {run_id}, {a.workers} worker(s)")
    env = trial.Env(
        client=client, jar=jar, jre=ct.ensure_jre(repo_root(Path(__file__)) / ".downloaded-libs" / "jre-cache") if a.agent == "jllm" else None,
        agent_image=mini.ensure_mini_image(client) if a.agent == "mini" else images.ensure_agent_image(client), grader_image=images.ensure_grader_image(client, a.upstream, commit),
        upstream=a.upstream, upstream_commit=commit, keys=keys, provider=a.provider, model=a.model, base_url=a.base_url,
        thinking=a.thinking, max_turns=a.max_turns, timeout=a.timeout, memory=a.memory, cpus=a.cpus, xmx=a.xmx, fake=a.fake,
        pricing=pricing_from_env(), run_tag=run_id.replace(":", "-"), agent=a.agent, oc_tar=oc_tar,
    )
    rows: list[TaskRow] = list(done.values())
    lock, stop = threading.Lock(), threading.Event()

    def save() -> None:
        run_dir.mkdir(parents=True, exist_ok=True)
        state.write_text(json.dumps([r.__dict__ for r in rows], default=list, indent=1), encoding="utf-8")

    def one(t) -> None:
        if stop.is_set():
            return
        r = trial.run_task(env, t, run_dir / "tasks" / t.task_id / "trial-1", 1)
        row = row_of(r, limits)
        with lock:
            over = budget.record(t.task_id, r.cli)
            if over:
                row = TaskRow(**{**row.__dict__, "over_cap": tuple(over)})
            rows.append(row)
            save()
            if budget.exhausted:
                stop.set()
        print(f"{t.task_id}: {'PASS' if row.passed else 'fail' if row.passed is False else 'ERROR'} "
              f"score={r.score} outcome={row.outcome}" + (f" ({row.error})" if row.error else ""), flush=True)

    t0 = time.monotonic()
    try:
        with ThreadPoolExecutor(max_workers=max(1, a.workers)) as pool:
            list(pool.map(one, todo))
    except KeyboardInterrupt:
        stop.set()
        for c in list(trial.ACTIVE):
            try:
                c.remove()
            except ct.ContainerError:
                pass
    unfinished = len(tasks) - len(rows)
    model = "fake" if a.fake else f"{a.provider}/{a.model}" + (f" [{a.agent}]" if a.agent != "jllm" else "")
    info = RunInfo(BENCH, run_id, datetime.now().isoformat(timespec="seconds"), model, git_commit(),
                   {"upstream": commit, "domain": a.domain, "max_turns": a.max_turns, "timeout": a.timeout or "task", "workers": a.workers,
                    "memory": a.memory, "cpus": a.cpus, "xmx": a.xmx, "isolated": False, "agent": a.agent, **({"opencode_sha256": oc_sha} if oc_sha else {}), "web": "off", "tasks": len(tasks)},
                   unfinished=unfinished, capped=bool(a.max_task_cost or a.max_run_cost), fake=a.fake,
                   duration_s=int(time.monotonic() - t0))
    print(write_summary(results_dir(), info, sorted(rows, key=lambda r: r.task_id)))
    if any(r.passed is None for r in rows):
        return EXIT_FAILED
    return EXIT_UNFINISHED if unfinished else EXIT_OK


if __name__ == "__main__":
    sys.exit(main())
