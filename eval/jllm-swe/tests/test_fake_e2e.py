"""Whole chain with the real jllm-cli jar and the fake provider: no model, no network, no Docker.

Skipped when the jar or a Java 21+ runtime is missing (build: mvn -pl jllm-cli -am package).
"""

import json
import subprocess

import pytest

from jllm_eval_common.budget import Limits
from jllm_eval_common.runinfo import JllmParams, find_jar
from jllm_swe.instances import load_instances
from jllm_swe.runner import java_exe, run_all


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


def test_fake_run_produces_patch(tmp_path, fixture_repo, instances_file):
    src, _ = fixture_repo
    params = JllmParams(limits=Limits(max_turns=5, timeout_sec=120), provider="fake")
    run_dir = run_all(load_instances(instances_file), params, str(src), "t1", fake=True, jar=JAR, results=tmp_path / "res")
    rows = [json.loads(l) for l in (run_dir / "predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    assert len(rows) == 1 and rows[0]["instance_id"] == "fixture__calc-1"
    assert "+    return a + b" in rows[0]["model_patch"] and ".jllm" not in rows[0]["model_patch"]
    result = json.loads((run_dir / "instances" / "fixture__calc-1" / "jllm-result.json").read_text(encoding="utf-8"))
    assert result["outcome"] == "completed" and result["toolCalls"][0]["name"] == "write_file"
    summary = (tmp_path / "res" / "swe" / "t1" / "summary.md").read_text(encoding="utf-8")
    assert "Passed: 1/1" in summary
