"""One jllm-cli run per instance; ``predictions.jsonl`` in the official SWE-bench format."""

from __future__ import annotations

import json
import os
import shutil
import subprocess
from dataclasses import dataclass, replace
from datetime import datetime
from pathlib import Path

from jllm_eval_common.budget import Limits, RunBudget
from jllm_eval_common.report import RunInfo, TaskRow, write_summary
from jllm_eval_common.result import JllmResult, exit_code_meaning, read_result
from jllm_eval_common.runinfo import JllmParams, find_jar, git_commit, results_dir

from . import workspace
from .instances import Instance
from .prompt import fake_prompt, issue_prompt


def java_exe(env: dict[str, str] | None = None) -> str:
    env = os.environ if env is None else env
    home = env.get("JAVA_HOME")
    if home:
        for name in ("java.exe", "java"):
            p = Path(home) / "bin" / name
            if p.is_file():
                return str(p)
    return "java"


@dataclass(frozen=True)
class Prediction:
    instance_id: str
    model_name_or_path: str
    model_patch: str

    def to_json(self) -> str:
        return json.dumps(
            {"instance_id": self.instance_id, "model_name_or_path": self.model_name_or_path, "model_patch": self.model_patch}
        )


def run_instance(
    inst: Instance, params: JllmParams, jar: Path, source: str, run_dir: Path, fake: bool, java: str | None = None
) -> tuple[Prediction, JllmResult]:
    """Checks out the repo, runs the CLI on the prompt, returns the patch and the CLI result.

    Never raises for a failing agent run: failure is in the result. Setup errors come back as outcome ``setup_failed``.
    """
    inst_dir = run_dir / "instances" / inst.instance_id
    workdir = inst_dir / "repo"
    result_file = inst_dir / "jllm-result.json"
    model = f"{params.provider or 'default'}/{params.model or ''}".rstrip("/")
    try:
        if inst_dir.exists():
            shutil.rmtree(inst_dir, ignore_errors=True)
        workspace.prepare(source.format(repo=inst.repo), inst.base_commit, workdir)
        prompt = fake_prompt(inst) if fake else issue_prompt(inst)
        cmd = [java or java_exe(), "-jar", str(jar), "--trust-project", *params.cli_args(str(workdir), str(result_file))]
        cmd += ["--prompt", prompt]
        # Hard stop slightly above the CLI's own --timeout, which should fire first.
        p = subprocess.run(
            cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=params.limits.timeout_sec + 60
        )
        (inst_dir / "cli-output.txt").write_text(p.stdout + "\n--- stderr ---\n" + p.stderr, encoding="utf-8")
        result = read_result(result_file)
        if not result.completed and result.error is None:
            result = replace(result, error=exit_code_meaning(p.returncode))
        patch = workspace.diff(workdir)
    except subprocess.TimeoutExpired:
        result, patch = JllmResult(outcome="timeout", error="hard timeout"), _safe_diff(workdir)
    except (RuntimeError, OSError) as e:
        result, patch = JllmResult(outcome="setup_failed", error=str(e)), ""
    (inst_dir / "patch.diff").write_text(patch, encoding="utf-8", newline="\n") if inst_dir.exists() else None
    return Prediction(inst.instance_id, model, patch), result


def _safe_diff(workdir: Path) -> str:
    try:
        return workspace.diff(workdir)
    except (RuntimeError, OSError):
        return ""


def run_all(
    instances: list[Instance],
    params: JllmParams,
    source: str,
    run_id: str,
    fake: bool = False,
    jar: Path | None = None,
    results: Path | None = None,
) -> Path:
    """Runs every instance, writes ``predictions.jsonl`` and the summary; returns the run folder.

    Instances are not scored here (see ``score``): in a fake run ``pass`` only means "a patch was produced".
    """
    results = results or results_dir()
    run_dir = results / "swe" / run_id
    run_dir.mkdir(parents=True, exist_ok=True)
    jar = jar or find_jar()
    budget = RunBudget(params.limits)
    rows: list[TaskRow] = []
    with (run_dir / "predictions.jsonl").open("w", encoding="utf-8", newline="\n") as out:
        for inst in instances:
            if budget.exhausted:
                rows.append(TaskRow(inst.instance_id, None, "skipped", error="run cost cap reached"))
                continue
            pred, res = run_instance(inst, params, jar, source, run_dir, fake)
            over = budget.record(inst.instance_id, res)
            out.write(pred.to_json() + "\n")
            out.flush()
            passed = bool(pred.model_patch.strip()) if res.outcome != "setup_failed" else None
            rows.append(
                TaskRow(inst.instance_id, passed, res.outcome, res.turns, res.cost_usd, res.duration_ms, tuple(over), res.error)
            )
    info = RunInfo(
        "swe",
        run_id,
        datetime.now().isoformat(timespec="seconds"),
        ("fake/echo (not scored: pass = patch produced)" if fake else (params.model or "default")),
        git_commit(),
        {"params": params.to_dict(), "fake": fake, "scored": False, "instances": len(instances)},
    )
    write_summary(results, info, rows)
    return run_dir
