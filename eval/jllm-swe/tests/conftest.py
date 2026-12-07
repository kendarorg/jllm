import json
import subprocess
from pathlib import Path

import pytest


def _git(cwd, *a):
    subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@t", *a], cwd=cwd, check=True, capture_output=True)


@pytest.fixture
def fixture_repo(tmp_path):
    """A tiny local repo with two commits; returns (path, first_commit)."""
    repo = tmp_path / "src"
    repo.mkdir()
    _git(repo, "init", "-q")
    (repo / "calc.py").write_text("def add(a, b):\n    return a - b\n", encoding="utf-8")
    _git(repo, "add", "-A")
    _git(repo, "commit", "-qm", "base")
    base = subprocess.run(["git", "rev-parse", "HEAD"], cwd=repo, capture_output=True, text=True).stdout.strip()
    (repo / "later.txt").write_text("not in base\n", encoding="utf-8")
    _git(repo, "add", "-A")
    _git(repo, "commit", "-qm", "later")
    return repo, base


@pytest.fixture
def instances_file(tmp_path, fixture_repo):
    _, base = fixture_repo
    inst = {
        "instance_id": "fixture__calc-1",
        "repo": "fixture/calc",
        "base_commit": base,
        "problem_statement": "add() subtracts instead of adding.",
        "fake_edits": [{"path": "calc.py", "content": "def add(a, b):\n    return a + b\n"}],
    }
    f = tmp_path / "instances.jsonl"
    f.write_text(json.dumps(inst) + "\n", encoding="utf-8")
    return f
