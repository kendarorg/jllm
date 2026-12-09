"""Scoring with the official harness (needs Docker): ``python -m swebench.harness.run_evaluation``.

After the harness, its report JSON is read and ``resolved`` / ``unresolved`` / ``error`` is written per instance into
the run (``run.json``) and the summary; the headline becomes "Resolved: x/n".
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path

from jllm_eval_common import dockerhost

from .runner import SETUP_OUTCOMES, RunState, trial_dir, write_run_summary
from .runspec import DEFAULT_DATASET, DEFAULT_SPLIT

# Free disk the Docker root should have for the prebuilt images with --cache_level env.
MIN_FREE_GB = 150
ERROR_LOG = "harness-error.log"  # the harness's traceback, written next to the trial when it crashes


def score_command(
    predictions: Path, run_id: str, dataset: str = DEFAULT_DATASET, workers: int = 1, split: str = DEFAULT_SPLIT,
    ids: tuple[str, ...] = (), extra: tuple[str, ...] = (),
) -> list[str]:
    cmd = [
        sys.executable, "-m", "swebench.harness.run_evaluation",
        "--dataset_name", dataset,
        "--split", split,
        "--predictions_path", str(predictions),
        "--max_workers", str(workers),
        "--run_id", run_id,
        "--cache_level", "env",
    ]
    if ids:
        cmd += ["--instance_ids", *ids]
    return [*cmd, *extra]


def harness_env() -> dict[str, str]:
    env = {**os.environ, "PYTHONUTF8": "1"}
    env["DOCKER_HOST"] = dockerhost.select()
    if os.name == "nt":  # swebench 4.x imports the POSIX-only `resource`
        shim = str(Path(__file__).resolve().parent / "winshim")
        env["PYTHONPATH"] = shim + os.pathsep + env.get("PYTHONPATH", "")
    return env


def run_harness(predictions: Path, run_id: str, cwd: Path, **kw) -> int:
    """Runs the official harness against the selected daemon. The daemon may be remote: nothing is bind-mounted here."""
    log = cwd / ERROR_LOG
    log.unlink(missing_ok=True)
    proc = subprocess.Popen(score_command(predictions, run_id, **kw), env=harness_env(), cwd=cwd, stderr=subprocess.PIPE)
    buf, hide = b"", False
    while chunk := proc.stderr.read1(4096):  # relay progress live, but keep a Python traceback out of the console
        buf += chunk
        hide = hide or b"Traceback (most recent call last)" in chunk
        if not hide:
            sys.stderr.buffer.write(chunk)
            sys.stderr.buffer.flush()
    code = proc.wait()
    if code and hide:
        log.write_bytes(buf)
    return code


def harness_error(cwd: Path) -> str | None:
    """The last line of the harness traceback (the exception), or None when it left none."""
    log = cwd / ERROR_LOG
    if not log.is_file():
        return None
    lines = [x.strip() for x in log.read_text(encoding="utf-8", errors="replace").splitlines() if x.strip()]
    return lines[-1] if lines else None


def outcomes_from_report(report: dict, submitted: list[str]) -> dict[str, str]:
    """``instance_id -> resolved | unresolved | error`` from a harness report. Empty patches are unresolved; an instance
    the harness did not finish is an error."""
    resolved = set(report.get("resolved_ids") or [])
    unresolved = set(report.get("unresolved_ids") or []) | set(report.get("empty_patch_ids") or [])
    out: dict[str, str] = {}
    for i in submitted:
        out[i] = "resolved" if i in resolved else ("unresolved" if i in unresolved else "error")
    return out


def find_report(cwd: Path, run_id: str) -> dict | None:
    files = sorted(cwd.glob(f"*.{run_id}.json"))
    if not files:
        return None
    return json.loads(files[-1].read_text(encoding="utf-8"))


def merge_outcomes(state: RunState, trial: int, outcomes: dict[str, str]) -> None:
    for r in state.rows:
        if r["trial"] == trial and r["task_id"] in outcomes:
            # an instance that never produced a patch because of a setup problem is an error, not unresolved
            r["resolution"] = "error" if r["outcome"] in SETUP_OUTCOMES else outcomes[r["task_id"]]


def score_run(state: RunState, run_dir: Path, results: Path, workers: int, harness=run_harness) -> bool:
    """Scores every trial of a complete run and rewrites ``run.json`` and the summary. False when the run is
    incomplete (never scored) or a harness run left no report."""
    spec = state.spec
    if state.unfinished():
        print("run is incomplete: not scored")
        return False
    ok = True
    for t in range(1, spec.trials + 1):
        tdir = trial_dir(run_dir, t)
        pred = tdir / "predictions.jsonl"
        lines = [json.loads(line) for line in pred.read_text(encoding="utf-8").splitlines() if line.strip()]
        submitted = [p["instance_id"] for p in lines]
        run_id = f"{run_dir.name}-t{t}"
        if all(not p["model_patch"].strip() for p in lines):
            outcomes = {i: "unresolved" for i in submitted}  # nothing to evaluate: the harness refuses empty input
        else:
            code = harness(pred.resolve(), run_id, tdir, dataset=spec.dataset, split=spec.split, workers=workers, ids=tuple(submitted))
            report = find_report(tdir, run_id)
            if report is None:
                print(f"ERROR: trial {t}: the scoring harness wrote no report (exit {code})", file=sys.stderr)
                err = harness_error(tdir)
                if err:
                    print(f"  cause: {err}\n  traceback: {tdir / ERROR_LOG}", file=sys.stderr)
                    if "timed out" in err.lower() or "ConnectionError" in err:
                        print("  the Docker daemon did not answer: check `docker ps -a` for a stuck container, "
                              "remove it, then rerun with --resume", file=sys.stderr)
                ok = False
                continue
            outcomes = outcomes_from_report(report, submitted)
        merge_outcomes(state, t, outcomes)
    if ok:
        state.scored = True
    state.save()
    write_run_summary(results, run_dir, state)
    return ok


def main(argv: list[str] | None = None) -> int:
    """``python -m jllm_swe.score RUN_DIR``: scores a finished run folder."""
    import argparse

    ap = argparse.ArgumentParser(prog="jllm_swe.score")
    ap.add_argument("run_dir", type=Path)
    ap.add_argument("--workers", type=int, default=2)
    a = ap.parse_args(argv)
    if not (a.run_dir / "run.json").is_file():
        raise SystemExit(f"not a run folder: {a.run_dir}")
    state = RunState.load(a.run_dir)
    return 0 if score_run(state, a.run_dir, a.run_dir.parent.parent, a.workers) else 1


if __name__ == "__main__":
    raise SystemExit(main())
