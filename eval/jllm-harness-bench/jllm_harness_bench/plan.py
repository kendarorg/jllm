"""How much to run: the questions asked on a terminal, the cost estimate and the confirmation.

Nothing large starts by default: a run takes the tasks named by ``--id`` or ``--limit`` (or ``--all``, in batches), and more
than ``MAX_TASKS_WITHOUT_YES`` tasks need ``--yes``. Size is fixed here, before the start, never by caps during the run.
"""

from __future__ import annotations

import os
import re
import sys
from collections.abc import Callable
from pathlib import Path

DEFAULT_TASKS = 3
MAX_TASKS_WITHOUT_YES = 20
DEFAULT_TRIALS = 1
DEFAULT_WORKERS = 2
DEFAULT_BATCH_SIZE = 5
DEFAULT_SCORE_WORKERS = 2
# Rough guess when no earlier run of the model exists: tokens per turn (context re-read + new output).
ASSUMED_INPUT_TOKENS_PER_TURN = 20_000
ASSUMED_OUTPUT_TOKENS_PER_TURN = 700

Ask = Callable[[str], str]

_COST = re.compile(r"^- Cost: ([\d.]+) USD", re.MULTILINE)
_COUNT = re.compile(r"^- (?:Passed|Resolved|Patch): \d+/(\d+)", re.MULTILINE)


class PlanError(ValueError):
    """Bad or missing size options."""


def interactive(yes: bool = False, env: dict[str, str] | None = None) -> bool:
    """True when questions may be asked: a terminal on both ends, no CI, no ``--yes``."""
    env = os.environ if env is None else env
    if yes or env.get("CI"):
        return False
    return sys.stdin.isatty() and sys.stdout.isatty()


def ask_int(ask: Ask, text: str, default: int, minimum: int = 1, maximum: int | None = None) -> int:
    while True:
        raw = ask(f"{text} [{default}]: ").strip()
        if not raw:
            return default
        if raw.isdigit() and minimum <= int(raw) and (maximum is None or int(raw) <= maximum):
            return int(raw)
        print(f"  enter a whole number from {minimum}" + (f" to {maximum}" if maximum else ""))


def decide_tasks(*, ids: list[str] | None, limit: int | None, take_all: bool, available: int, yes: bool,
                 is_interactive: bool, ask: Ask = input) -> int:
    """How many tasks: ``--id`` count, ``--limit``, ``--all``, else asked on a terminal. One of them is required."""
    modes = [m for m in (bool(ids), limit is not None, take_all) if m]
    if len(modes) > 1:
        raise PlanError("give one of --id, --limit or --all")
    if limit is not None and limit < 1:
        raise PlanError("--limit must be at least 1")
    if ids:
        n = len(ids)
    elif limit is not None:
        n = limit
    elif take_all:
        n = available
    elif is_interactive:
        n = ask_int(ask, "How many tasks", min(DEFAULT_TASKS, available), 1, None if yes else MAX_TASKS_WITHOUT_YES)
    else:
        raise PlanError("give --limit N, --id ID or --all (a run never takes every task by default)")
    if n < 1:
        raise PlanError("no task selected")
    if n > MAX_TASKS_WITHOUT_YES and not yes:
        raise PlanError(f"{n} tasks: more than {MAX_TASKS_WITHOUT_YES} needs --yes")
    return n


def decide_trials(*, trials: int | None, fake: bool, is_interactive: bool, ask: Ask = input) -> int:
    if fake:
        if trials not in (None, 1):
            raise PlanError("fake runs have one trial: the fake provider is deterministic")
        return 1
    if trials is not None:
        if trials < 1:
            raise PlanError("--trials must be at least 1")
        return trials
    return ask_int(ask, "Trials per task", DEFAULT_TRIALS) if is_interactive else DEFAULT_TRIALS


def decide_workers(*, workers: int | None, proposal: int, is_interactive: bool, ask: Ask = input) -> int:
    """Parallel task containers: ``--workers``; on a terminal asked, proposed from the daemon size."""
    if workers is not None:
        if workers < 1:
            raise PlanError("--workers must be at least 1")
        return workers
    return ask_int(ask, "Workers (task containers in parallel)", proposal) if is_interactive else DEFAULT_WORKERS


def mean_cost_per_task(bench: Path, model: str) -> tuple[float, int] | None:
    """(mean cost per task, tasks) over the final real runs of ``model`` under ``bench``; None without any."""
    total, n = 0.0, 0
    for f in bench.glob("*/summary.md"):
        text = f.read_text(encoding="utf-8")
        if f"\n- Model: {model}\n" not in text or "\n- Status: final\n" not in text:
            continue
        cost, count = _COST.search(text), _COUNT.search(text)
        if cost and count and float(cost[1]) > 0:  # cost 0: the run had no PRICE_* set, so it says nothing about the price
            total += float(cost[1])
            n += int(count[1])
    return (total / n, n) if n else None


def estimate(units: int, max_turns: int, pricing: dict[str, float], model: str, bench: Path, fake: bool) -> str:
    """One line: the expected cost of the run, from earlier final runs of the model, else a labelled rough guess."""
    if fake:
        return "none (fake provider)"
    known = mean_cost_per_task(bench, model)
    if known:
        per, n = known
        return f"~{per * units:.2f} USD ({per:.4f} per task, mean of {n} earlier tasks with {model})"
    tokens_in = max_turns * ASSUMED_INPUT_TOKENS_PER_TURN * units
    tokens_out = max_turns * ASSUMED_OUTPUT_TOKENS_PER_TURN * units
    base = f"rough, at most {tokens_in / 1e6:.1f}M input and {tokens_out / 1e6:.2f}M output tokens (max turns x assumed tokens per turn)"
    if "input" in pricing and "output" in pricing:
        usd = (tokens_in * pricing["input"] + tokens_out * pricing["output"]) / 1e6
        return f"{base}: up to ~{usd:.2f} USD at the given prices (cache reads make it lower)"
    return base + "; set PRICE_INPUT / PRICE_OUTPUT (USD per million tokens) for a dollar figure"


def confirm(ask: Ask = input) -> bool:
    """Default is No."""
    return ask("Continue? [y/N] ").strip().lower() in ("y", "yes")
