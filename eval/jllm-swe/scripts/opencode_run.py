"""Run opencode on a set of SWE-bench instances in Docker (one container each) and write OUT/preds.json.

``opencode_run.py --out DIR --id ID... --model M --base-url URL [options]``; scored afterwards by ``mini_score.py``
(``--agent opencode``). The key, when the endpoint needs one, comes from ``OPENCODE_ENDPOINT_KEY`` (never from options).
"""
import argparse
import os
import sys
from pathlib import Path

from jllm_swe import opencode


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--out", required=True)
    p.add_argument("--id", action="append", required=True, dest="ids")
    p.add_argument("--dataset", required=True)
    p.add_argument("--split", default="test")
    p.add_argument("--model", required=True)
    p.add_argument("--base-url", required=True)
    p.add_argument("--workers", type=int, default=2)
    p.add_argument("--timeout", type=int, default=7200)
    p.add_argument("--memory", default="4g")
    p.add_argument("--cpus", type=float, default=2.0)
    p.add_argument("--network", default="bridge")
    p.add_argument("--context", type=int, default=131072)
    p.add_argument("--max-output", type=int, default=16384)
    p.add_argument("--version", default="latest/download")
    p.add_argument("--cache-dir", default=str(Path(__file__).resolve().parents[2] / "results" / "_cache"))
    a = p.parse_args()
    spec = opencode.OpenCodeSpec(a.model, a.base_url, a.context, a.max_output, a.timeout, a.memory, a.cpus, a.network, a.version)
    out = Path(a.out).resolve()
    out.mkdir(parents=True, exist_ok=True)
    insts = opencode.load_instances(a.dataset, a.split, a.ids)
    preds = opencode.run_batch(spec, insts, out, os.environ.get(opencode.KEY_ENV, ""), a.workers, Path(a.cache_dir))
    missing = [i for i in a.ids if i not in preds]
    if missing:
        print(f"WARN: no prediction for {', '.join(missing)} (setup failed; rerun with --resume)", file=sys.stderr)
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
