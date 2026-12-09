"""One SWE-bench Lite instance, ``--fake gold``, in its instance container with ``network_mode=none``.

Needs a docker daemon, network access (dataset, instance image, JRE download), the jllm-cli jar. Skipped otherwise.
It does not run the official harness: the patch must be non-empty and the CLI must complete without denials.
"""

import json

import pytest

from jllm_eval_common.runinfo import find_jar
from jllm_swe import container
from jllm_swe.fetch import fetch_rows
from jllm_swe.instances import Instance
from jllm_swe.runner import Env, execute, start_state
from jllm_swe.runspec import RunSpec

INSTANCE = "pallets__flask-4045"

pytestmark = pytest.mark.docker


def _daemon():
    try:
        return container.connect()
    except (SystemExit, container.ContainerError, ImportError):
        return None


def test_gold_replay_in_the_instance_container(tmp_path):
    client = _daemon()
    if client is None:
        pytest.skip("no docker daemon")
    try:
        jar = find_jar()
    except FileNotFoundError:
        pytest.skip("no jllm-cli jar")
    rows = fetch_rows("princeton-nlp/SWE-bench_Lite", "test", [INSTANCE])
    inst = Instance(rows[0]["instance_id"], rows[0]["repo"], rows[0]["base_commit"], rows[0]["problem_statement"], rows[0])
    spec = RunSpec(instance_ids=(INSTANCE,), fake="gold", max_turns=10, timeout=300)
    env = Env(jar=jar, client=client, jre=container.ensure_jre(tmp_path / "cache"))
    results = tmp_path / "res"
    run_dir = results / "swe" / "docker-e2e"
    state = start_state(run_dir, spec, env, 1)
    assert execute(state, [inst], run_dir, results, env) == 0
    row = state.rows[0]
    assert row["outcome"] == "completed", row["error"]
    assert row["denied"] == 0 and row["patch_files"] >= 1
    pred = json.loads((run_dir / "trial-1" / "predictions.jsonl").read_text(encoding="utf-8").splitlines()[0])
    assert pred["model_patch"].startswith("diff --git")
    assert not client.containers.list(all=True, filters={"label": "jllm-swe=1", "name": "docker-e2e"})  # removed
