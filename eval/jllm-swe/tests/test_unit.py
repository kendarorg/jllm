import json

import pytest

from jllm_swe import workspace
from jllm_swe.instances import load_instances
from jllm_swe.prompt import fake_prompt, issue_prompt
from jllm_swe.runner import Prediction


def test_load_and_filter(instances_file):
    assert len(load_instances(instances_file)) == 1
    assert load_instances(instances_file, ids=["nope"]) == []
    assert load_instances(instances_file, limit=0) == []


def test_bad_line(tmp_path):
    f = tmp_path / "x.jsonl"
    f.write_text('{"instance_id": "a"}\n', encoding="utf-8")
    with pytest.raises(ValueError, match=":1:"):
        load_instances(f)


def test_prompt_is_issue_only(instances_file):
    inst = load_instances(instances_file)[0]
    assert issue_prompt(inst) == "add() subtracts instead of adding."


def test_fake_prompt_is_canned_json(instances_file):
    inst = load_instances(instances_file)[0]
    p = fake_prompt(inst)
    assert p.startswith("!cannedlist ")
    canned = json.loads(p.removeprefix("!cannedlist "))
    assert canned[0]["toolUses"][0]["name"] == "write_file" and canned[-1] == "done"


def test_prepare_checks_out_base_and_diff_ignores_jllm(tmp_path, fixture_repo):
    src, base = fixture_repo
    dest = tmp_path / "w"
    workspace.prepare(str(src), base, dest)
    assert not (dest / "later.txt").exists()
    assert workspace.diff(dest) == ""
    (dest / ".jllm").mkdir()
    (dest / ".jllm" / "state").write_text("x", encoding="utf-8")
    assert workspace.diff(dest) == ""
    (dest / "calc.py").write_text("def add(a, b):\n    return a + b\n", encoding="utf-8")
    (dest / "new.py").write_text("x = 1\n", encoding="utf-8")
    d = workspace.diff(dest)
    assert "+    return a + b" in d and "new.py" in d and ".jllm" not in d


def test_prepare_refuses_non_empty(tmp_path, fixture_repo):
    src, base = fixture_repo
    (tmp_path / "w").mkdir()
    (tmp_path / "w" / "f").write_text("x", encoding="utf-8")
    with pytest.raises(FileExistsError):
        workspace.prepare(str(src), base, tmp_path / "w")


def test_prediction_format():
    row = json.loads(Prediction("i", "m", "diff").to_json())
    assert set(row) == {"instance_id", "model_name_or_path", "model_patch"}
