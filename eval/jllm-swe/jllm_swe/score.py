"""Scoring with the official harness (needs Docker, run in WSL/Linux): ``python -m swebench.harness.run_evaluation``.

``swebench`` is not a dependency of this package: install it where scoring runs.
"""

from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

from jllm_eval_common import dockerhost


def score_command(predictions: Path, run_id: str, dataset: str = "princeton-nlp/SWE-bench_Lite", workers: int = 1, extra: tuple[str, ...] = ()) -> list[str]:
    return [
        sys.executable, "-m", "swebench.harness.run_evaluation",
        "--dataset_name", dataset,
        "--predictions_path", str(predictions),
        "--max_workers", str(workers),
        "--run_id", run_id,
        *extra,
    ]


def score(predictions: Path, run_id: str, cwd: Path | None = None, **kw) -> int:
    """Runs the official harness against the selected daemon (``DOCKER_HOST`` first, see ``dockerhost``, then local docker, then the socket files).

    The daemon may be remote: nothing here bind-mounts a local path; the harness builds its images on the daemon.
    """
    env = {**os.environ, "PYTHONUTF8": "1"}
    env["DOCKER_HOST"] = dockerhost.select()
    if os.name == "nt":  # swebench 4.x imports the POSIX-only `resource`
        shim = str(Path(__file__).resolve().parent / "winshim")
        env["PYTHONPATH"] = shim + os.pathsep + env.get("PYTHONPATH", "")
    return subprocess.run(score_command(predictions, run_id, **kw), env=env, cwd=cwd).returncode


def main(argv: list[str] | None = None) -> int:
    """``python -m jllm_swe.score RUN_DIR``: scores ``RUN_DIR/predictions.jsonl``; the report lands in RUN_DIR."""
    import argparse

    ap = argparse.ArgumentParser(prog="jllm_swe.score")
    ap.add_argument("run_dir", type=Path)
    ap.add_argument("--dataset", default="princeton-nlp/SWE-bench_Lite")
    ap.add_argument("--workers", type=int, default=2)
    a = ap.parse_args(argv)
    pred = a.run_dir / "predictions.jsonl"
    if not pred.is_file():
        raise SystemExit(f"no predictions: {pred}")
    if not any('"model_patch": ""' not in line for line in pred.read_text(encoding="utf-8").splitlines()):
        raise SystemExit("all patches are empty: nothing to score")
    return score(pred.resolve(), a.run_dir.name, cwd=a.run_dir, dataset=a.dataset, workers=a.workers)


if __name__ == "__main__":
    raise SystemExit(main())
