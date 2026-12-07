"""``jllm-swe run``: run instances through the jllm CLI and write predictions."""

from __future__ import annotations

import argparse
from datetime import datetime

from jllm_eval_common.budget import Limits
from jllm_eval_common.runinfo import JllmParams, pricing_from_env

from .instances import load_instances
from .runner import run_all


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="jllm-swe")
    ap.add_argument("--instances", required=True, help="JSONL of SWE-bench instances")
    ap.add_argument("--id", action="append", dest="ids", help="only this instance (repeatable)")
    ap.add_argument("--limit", type=int)
    ap.add_argument("--source", default="https://github.com/{repo}.git",
                    help="clone source; {repo} = owner/name (a local path works for fixtures)")
    ap.add_argument("--fake", action="store_true", help="fake provider with a scripted scenario (no model, not scored)")
    ap.add_argument("--provider")
    ap.add_argument("--model")
    ap.add_argument("--base-url")
    ap.add_argument("--max-turns", type=int, default=50)
    ap.add_argument("--timeout", type=int, default=1800)
    ap.add_argument("--max-task-cost", type=float)
    ap.add_argument("--max-run-cost", type=float)
    ap.add_argument("--run-id", default=None)
    a = ap.parse_args(argv)

    limits = Limits(a.max_turns, a.timeout, a.max_task_cost, a.max_run_cost)
    params = JllmParams(
        limits=limits,
        provider="fake" if a.fake else a.provider,
        model=None if a.fake else a.model,
        base_url=a.base_url,
        pricing=pricing_from_env(),
    )
    run_id = a.run_id or datetime.now().strftime("%Y%m%d-%H%M%S") + ("-fake" if a.fake else "")
    insts = load_instances(a.instances, a.ids, a.limit)
    run_dir = run_all(insts, params, a.source, run_id, fake=a.fake)
    print(f"run folder: {run_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
