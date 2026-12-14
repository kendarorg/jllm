"""How much to run: the questions asked on a terminal, the cost estimate and the confirmation.

The account is limited: nothing large starts by default. Size is controlled here, before the start (instances x
trials), never by cost caps during the run.
"""

from __future__ import annotations

import json
import os
import sys
from pathlib import Path
from typing import Callable

from .runspec import RunSpec

DEFAULT_INSTANCES = 3
MAX_INSTANCES_WITHOUT_YES = 20
DEFAULT_TRIALS = 1
DEFAULT_AGENT_WORKERS = 2
DEFAULT_SCORE_WORKERS = 2
# Rough guess when no earlier run of the model exists: tokens per turn (context re-read + new output).
ASSUMED_INPUT_TOKENS_PER_TURN = 20_000
ASSUMED_OUTPUT_TOKENS_PER_TURN = 700

Ask = Callable[[str], str]


class PlanError(SystemExit):
    """Bad or missing size options; exit code 2."""

    def __init__(self, msg: str) -> None:
        super().__init__(2)
        print(f"ERROR: {msg}", file=sys.stderr)


def interactive(yes: bool = False, env: dict[str, str] | None = None) -> bool:
    """True when questions may be asked: a terminal on both ends, no CI, no ``--yes``."""
    env = os.environ if env is None else env
    if yes or env.get("CI"):
        return False
    return sys.stdin.isatty() and sys.stdout.isatty()


def ask_net(ask: Ask = input) -> str:
    """Network of the agent containers: closed (default) or open."""
    while True:
        raw = ask("Network in the containers: closed (model endpoint only, isolated) or open (internet, not isolated) [closed]: ").strip().lower()
        if raw in ("", "c", "closed"):
            return "closed"
        if raw in ("o", "open"):
            return "open"
        print("  enter closed or open")


def _ask_int(ask: Ask, text: str, default: int, minimum: int = 1, maximum: int | None = None) -> int:
    while True:
        raw = ask(f"{text} [{default}]: ").strip()
        if not raw:
            return default
        if raw.isdigit() and int(raw) >= minimum and (maximum is None or int(raw) <= maximum):
            return int(raw)
        print(f"  enter a whole number from {minimum}" + (f" to {maximum}" if maximum else ""))


def decide_size(
    *, ids: list[str] | None, limit: int | None, trials: int | None, fake: bool, yes: bool, is_interactive: bool,
    ask: Ask = input,
) -> tuple[int | None, int]:
    """(limit, trials). Interactive: asks what is missing. Otherwise ``--limit`` or ``--id`` is required.

    Without ``--yes`` at most ``MAX_INSTANCES_WITHOUT_YES`` instances; fake runs always have one trial.
    """
    n = len(ids) if ids else limit
    if n is None:
        if not is_interactive:
            raise PlanError("give --limit or --id (a run never takes the whole dataset by default)")
        limit = n = _ask_int(ask, "How many instances", DEFAULT_INSTANCES, 1, None if yes else MAX_INSTANCES_WITHOUT_YES)
    if n > MAX_INSTANCES_WITHOUT_YES and not yes:
        raise PlanError(f"{n} instances: more than {MAX_INSTANCES_WITHOUT_YES} needs --yes")
    if fake:
        if trials not in (None, 1):
            raise PlanError("fake runs have one trial: the fake provider is deterministic")
        return limit, 1
    if trials is None:
        trials = _ask_int(ask, "Trials per instance", DEFAULT_TRIALS) if is_interactive else DEFAULT_TRIALS
    return limit, trials


def mean_cost_per_instance(results: Path, model: str, exclude_run: str | None = None) -> tuple[float, int] | None:
    """(mean cost per instance, instances) over the final real runs of ``model`` in ``<results>/swe``; None without any."""
    total, n = 0.0, 0
    for f in sorted((results / "swe").glob("*/run.json")):
        if f.parent.name == exclude_run:
            continue
        try:
            d = json.loads(f.read_text(encoding="utf-8"))
            spec = d["spec"]
        except (OSError, ValueError, KeyError):
            continue
        done = len(d.get("rows") or [])
        if spec.get("fake") or done < len(spec.get("instance_ids", [])) * int(spec.get("trials", 1)):
            continue
        if f"{spec.get('provider') or 'default'}/{spec.get('model') or ''}".rstrip("/") != model:
            continue
        total += sum(r["cost_usd"] for r in d["rows"])
        n += done
    return (total / n, n) if n else None


def estimate(spec: RunSpec, results: Path, pricing: dict[str, float], model: str, run_id: str | None = None) -> str:
    """One line: the expected cost of the run, from earlier runs of the model, else a labelled rough guess."""
    attempts = len(spec.instance_ids) * spec.trials
    if spec.fake:
        return "none (fake provider)"
    known = mean_cost_per_instance(results, model, run_id)
    if known:
        per, n = known
        return f"~{per * attempts:.2f} USD ({per:.3f} per instance, mean of {n} earlier instances with {model})"
    tokens_in = spec.max_turns * ASSUMED_INPUT_TOKENS_PER_TURN * attempts
    tokens_out = spec.max_turns * ASSUMED_OUTPUT_TOKENS_PER_TURN * attempts
    base = f"rough, at most {tokens_in / 1e6:.1f}M input and {tokens_out / 1e6:.2f}M output tokens (max turns x assumed tokens per turn)"
    if "input" in pricing and "output" in pricing:
        usd = (tokens_in * pricing["input"] + tokens_out * pricing["output"]) / 1e6
        return f"{base}: up to ~{usd:.2f} USD at the given prices (cache reads make it lower)"
    return base + "; set PRICE_INPUT / PRICE_OUTPUT (USD per million tokens) for a dollar figure"


def summary_text(spec: RunSpec, model: str, estimate_line: str, remaining: int | None = None, workers: int = 1) -> str:
    lines = [
        f"  dataset:    {spec.dataset} ({spec.split})",
        f"  instances:  {len(spec.instance_ids)}: {', '.join(spec.instance_ids)}",
        f"  trials:     {spec.trials}" + (f" (to run: {remaining})" if remaining is not None else ""),
        f"  model:      {model}   thinking: {spec.thinking or 'provider default'}",
        f"  max turns:  {spec.max_turns}   timeout: {spec.timeout} s   workers: {workers}",
        f"  network:    {spec.network_mode}   backend: {spec.backend}",
        f"  cost caps:  {'task ' + str(spec.max_task_cost) + ' USD, run ' + str(spec.max_run_cost) + ' USD: the run is marked capped and is not a benchmark result' if spec.capped else 'none'}",
        f"  estimate:   {estimate_line}",
    ]
    return "\n".join(lines)


def confirm(ask: Ask = input) -> bool:
    """Default is No."""
    return ask("Continue? [y/N] ").strip().lower() in ("y", "yes")

