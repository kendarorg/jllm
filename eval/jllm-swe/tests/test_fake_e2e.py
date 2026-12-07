"""Whole chain with the real jllm-cli jar and the fake provider on a local fixture repo (host backend): no model, no
network, no Docker. The CLI runs with the benchmark settings profile and an empty home.

Skipped when the jar or a Java 21+ runtime is missing (build: mvn -pl jllm-cli -am package).
"""

import json
import subprocess

import pytest

from jllm_eval_common.runinfo import find_jar
from jllm_swe import runner
from jllm_swe.instances import load_instances
from jllm_swe.runner import Env, RunState, execute, java_exe, start_state, write_run_summary
from jllm_swe.runspec import RunSpec


def _java_ok():
    try:
        out = subprocess.run([java_exe(), "-version"], capture_output=True, text=True).stderr
        return int(out.split('"')[1].split(".")[0]) >= 21
    except (OSError, IndexError, ValueError):
        return False


try:
    JAR = find_jar()
except FileNotFoundError:
    JAR = None

pytestmark = pytest.mark.skipif(JAR is None or not _java_ok(), reason="needs jllm-cli jar and Java 21+")


def _run(tmp_path, fixture_repo, instances_file, mode, run_id):
    src, _ = fixture_repo
    insts = load_instances(instances_file)
    spec = RunSpec(
        instance_ids=tuple(i.instance_id for i in insts), fake=mode, backend="host", source=str(src), max_turns=5, timeout=120
    )
    env = Env(jar=JAR)
    results = tmp_path / "res"
    run_dir = results / "swe" / run_id
    state = start_state(run_dir, spec, env, 1)
    code = execute(state, insts, run_dir, results, env)
    return code, run_dir, state, results


def test_fake_edits_run_produces_patch_without_denials(tmp_path, fixture_repo, instances_file):
    code, run_dir, state, results = _run(tmp_path, fixture_repo, instances_file, "edits", "t1")
    assert code == 0
    rows = [json.loads(line) for line in (run_dir / "trial-1" / "predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    assert len(rows) == 1 and rows[0]["instance_id"] == "fixture__calc-1" and rows[0]["model_name_or_path"] == "fake/edits"
    assert "+    return a + b" in rows[0]["model_patch"] and ".jllm" not in rows[0]["model_patch"]
    inst = run_dir / "trial-1" / "instances" / "fixture__calc-1"
    result = json.loads((inst / "jllm-result.json").read_text(encoding="utf-8"))
    assert result["outcome"] == "completed" and result["toolCalls"][0]["name"] == "write_file"
    assert result["deniedCount"] == 0
    assert state.rows[0]["denied"] == 0 and state.rows[0]["patch_files"] == 1
    summary = (results / "swe" / "t1" / "summary.md").read_text(encoding="utf-8")
    assert "- Patch: 1/1" in summary and "fake (not a benchmark result)" in summary
    assert not (results / "swe" / "index.md").exists()  # fake runs are kept out of the benchmark index


def test_fake_noop_gives_empty_patch(tmp_path, fixture_repo, instances_file):
    code, run_dir, state, _ = _run(tmp_path, fixture_repo, instances_file, "noop", "t2")
    assert code == 0
    row = json.loads((run_dir / "trial-1" / "predictions.jsonl").read_text(encoding="utf-8").splitlines()[0])
    assert row["model_patch"] == "" and state.rows[0]["passed"] is False and state.rows[0]["outcome"] == "completed"


def test_fake_gold_replay_applies_the_gold_patch(tmp_path, fixture_repo, instances_file):
    # the tool profile allows /tmp for write_file; `cd /testbed` does not exist on the host, so only the write happens there
    code, run_dir, state, _ = _run(tmp_path, fixture_repo, instances_file, "gold", "t3")
    assert code == 0
    result = json.loads((run_dir / "trial-1" / "instances" / "fixture__calc-1" / "jllm-result.json").read_text(encoding="utf-8"))
    assert [c["name"] for c in result["toolCalls"]] == ["write_file", "bash"]
    assert result["deniedCount"] == 0


def test_resume_runs_only_what_is_missing(tmp_path, fixture_repo, instances_file):
    code, run_dir, state, results = _run(tmp_path, fixture_repo, instances_file, "edits", "t4")
    before = (run_dir / "trial-1" / "predictions.jsonl").read_text(encoding="utf-8")
    state2 = RunState.load(run_dir)
    assert state2.spec == state.spec and len(state2.rows) == 1
    code = execute(state2, load_instances(instances_file), run_dir, results, Env(jar=JAR))
    assert code == 0 and (run_dir / "trial-1" / "predictions.jsonl").read_text(encoding="utf-8") == before
    write_run_summary(results, run_dir, state2)
    assert runner.EXIT_OK == 0
