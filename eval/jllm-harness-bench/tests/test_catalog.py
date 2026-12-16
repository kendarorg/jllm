from pathlib import Path

import pytest

from jllm_harness_bench.tasks import Task, dir_tar, select
from jllm_harness_bench.grading import manifest_from_tar


def t(i, domain="Software Engineering", **meta):
    base = {"outcome_test": "tests/test_outcome.py", "prompt_file": "instruction.md", **meta}
    return Task(i, "", domain, "easy", Path("/nonexistent") / i, base)


T = [t("b"), t("a"), t("c", "Finance"), t("d", hooks_module="x"), t("e", semantic_judge={"a": 1})]


def test_default_selection_skips_unsupported_and_other_domains():
    assert [x.task_id for x in select(T)] == ["a", "b"]
    assert [x.task_id for x in select(T, limit=1)] == ["a"]


def test_ids_errors():
    assert [x.task_id for x in select(T, ids=["b"])] == ["b"]
    for bad in (["c"], ["zz"], ["d"], ["e"]):
        with pytest.raises(ValueError):
            select(T, ids=bad)


def test_manifest_from_seed_tar(tmp_path):
    (tmp_path / "src").mkdir()
    (tmp_path / "src" / "a.py").write_text("x")
    (tmp_path / "src" / "a.pyc").write_text("x")
    m = manifest_from_tar(dir_tar(tmp_path, "workspace"))
    assert set(m) == {"src/", "src/a.py"}
    assert m["src/a.py"]["size"] == 1
