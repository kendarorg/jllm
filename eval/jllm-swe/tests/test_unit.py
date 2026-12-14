import argparse
import json
import subprocess

import pytest

from jllm_eval_common.result import Denial, JllmResult
from jllm_swe import container, plan, profile, workspace
from jllm_swe.cli import build_parser, check_keys, check_resume
from jllm_swe.instances import load_instances
from jllm_swe.prompt import fake_prompt, fake_script, issue_prompt
from jllm_swe.runner import Prediction, RunState, _finish, is_usage_limit, make_row, rewrite_predictions
from jllm_swe.runspec import RunSpec
from jllm_swe.score import merge_outcomes, outcomes_from_report, score_command, score_run


def test_load_and_filter(instances_file):
    assert len(load_instances(instances_file)) == 1
    assert load_instances(instances_file, ids=["nope"]) == []
    assert load_instances(instances_file, limit=0) == []


def test_bad_line(tmp_path):
    f = tmp_path / "x.jsonl"
    f.write_text('{"instance_id": "a"}\n', encoding="utf-8")
    with pytest.raises(ValueError, match=":1:"):
        load_instances(f)


# ---- prompts and fake scripts

def test_prompt_is_issue_only(instances_file):
    inst = load_instances(instances_file)[0]
    assert issue_prompt(inst) == "add() subtracts instead of adding."


def test_fake_edits_script(instances_file):
    inst = load_instances(instances_file)[0]
    s = fake_script(inst, "edits")
    assert s[0]["toolUses"][0]["name"] == "write_file" and s[-1]["text"] == "done"
    assert fake_prompt(inst, "edits").startswith("!cannedlist ")


def test_fake_gold_script_is_three_separate_entries(instances_file):
    inst = load_instances(instances_file)[0]
    s = fake_script(inst, "gold")
    assert len(s) == 3  # no filler first: entry 1 answers the !cannedlist command itself
    assert [len(e["toolUses"]) for e in s[:2]] == [1, 1]  # calls of one response run concurrently: one per entry
    assert s[0]["toolUses"][0] == {"name": "write_file", "input": {"path": "/tmp/gold.patch", "content": inst.gold_patch}}
    assert s[1]["toolUses"][0]["input"]["command"] == "cd /testbed && git apply /tmp/gold.patch"
    assert s[2] == {"text": "done", "stopReason": "end_turn"}
    assert json.loads(fake_prompt(inst, "gold").removeprefix("!cannedlist ")) == s


def test_fake_noop_script_and_errors(instances_file, tmp_path):
    inst = load_instances(instances_file)[0]
    assert fake_script(inst, "noop") == [{"text": "done", "stopReason": "end_turn"}]
    with pytest.raises(ValueError, match="unknown fake mode"):
        fake_script(inst, "x")
    nogold = load_instances(instances_file)[0].__class__(inst.instance_id, inst.repo, inst.base_commit, "p", {})
    with pytest.raises(ValueError, match="no gold"):
        fake_script(nogold, "gold")


# ---- settings profile

def test_settings_profile_is_valid_and_denies_the_outside():
    data = profile.load_settings()  # raises when a rule is missing
    deny = data["permissions"]["deny"]
    for rule in ("web_fetch", "web_search", "task", "mcp__.*"):
        assert rule in deny
    assert data["providers"] == [] and data["mcpServers"] == [] and data["restApis"] == [] and data["plugins"] == {}
    assert any(r.startswith("bash") for r in data["permissions"]["allow"])


def test_settings_problems_flags_fast_provider_and_missing_deny():
    bad = {"permissions": {"deny": ["web_fetch"]}, "providers": [{"name": "p", "fast": True}]}
    problems = profile.settings_problems(bad)
    assert any("fast provider" in p for p in problems) and any("'task'" in p for p in problems)
    assert any("'providers' must be empty" in p for p in problems)


def test_hashes(tmp_path):
    f = tmp_path / "a"
    f.write_bytes(b"abc")
    assert profile.sha256_file(f) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"


# ---- history strip, check and diff on a host repo

def _clone_with_future(tmp_path, fixture_repo):
    src, base = fixture_repo
    dest = tmp_path / "w"
    git, anchor = workspace.prepare(str(src), base, dest)
    return dest, git, anchor, base


def test_prepare_has_only_the_base_commit(tmp_path, fixture_repo):
    dest, git, anchor, base = _clone_with_future(tmp_path, fixture_repo)
    assert anchor == base and not (dest / "later.txt").exists()
    assert git("rev-list", "--all").split() == [base] and git("remote").strip() == ""
    assert workspace.refs(git) == ["refs/heads/jllm-base"]
    p = subprocess.run(["git", "cat-file", "-e", "v-later"], cwd=dest, capture_output=True)
    assert p.returncode != 0  # the future tag is not there
    workspace.check_history(git, base)


def test_strip_history_removes_refs_remotes_and_reflog(tmp_path, fixture_repo):
    src, base = fixture_repo
    dest = tmp_path / "full"
    subprocess.run(["git", "clone", "-q", str(src), str(dest)], check=True, capture_output=True)  # has origin + later commit
    git = workspace.host_git(dest)
    assert len(git("rev-list", "--all").split()) == 2
    git("checkout", "-q", "-f", "--detach", base)
    workspace.strip_history(git)
    assert git("remote").strip() == "" and git("rev-list", "--all").split() == [base]
    workspace.check_history(git, base)


def test_history_problems_logic():
    assert workspace.history_problems("a\nb\n", "b\na\n", []) == []
    assert workspace.history_problems("a\nb\n", "a\n", []) and "reachable" in workspace.history_problems("a\nb\n", "a\n", [])[0]
    assert workspace.history_problems("a\nb\n", "a\nb\n", ["SWE-bench"]) == []  # the setup commit of the instance image
    assert workspace.history_problems("a\nb\n", "a\nb\n", ["fix the bug"])
    assert workspace.history_problems("a\nb\nc\n", "a\nb\nc\n", ["SWE-bench", "SWE-bench"])


def test_check_history_fails_when_future_is_reachable(tmp_path, fixture_repo):
    src, base = fixture_repo
    dest = tmp_path / "full"
    subprocess.run(["git", "clone", "-q", str(src), str(dest)], check=True, capture_output=True)
    git = workspace.host_git(dest)
    with pytest.raises(RuntimeError, match="history not clean"):
        workspace.check_history(git, base)


def test_diff_excludes_noise(tmp_path, fixture_repo):
    dest, git, anchor, _ = _clone_with_future(tmp_path, fixture_repo)
    assert workspace.diff(git, anchor) == ""
    for rel in (".jllm/state", "pkg/__pycache__/x.cpython-311.pyc", "y.pyc", ".pytest_cache/v", "a.egg-info/PKG-INFO",
                "build/lib/x.py", "dist/x.whl", ".tox/t", ".venv/bin/p"):
        f = dest / rel
        f.parent.mkdir(parents=True, exist_ok=True)
        f.write_text("x", encoding="utf-8")
    assert workspace.diff(git, anchor) == ""
    (dest / "calc.py").write_text("def add(a, b):\n    return a + b\n", encoding="utf-8", newline="\n")
    (dest / "new.py").write_text("x = 1\n", encoding="utf-8")
    d = workspace.diff(git, anchor)
    assert "+    return a + b" in d and "new.py" in d and ".jllm" not in d and "pycache" not in d and "egg-info" not in d
    assert workspace.patch_stats(d) == (len(d.encode()), 2)


def test_diff_survives_an_ignored_build_folder(tmp_path, fixture_repo):
    dest, git, anchor, _ = _clone_with_future(tmp_path, fixture_repo)
    (dest / ".gitignore").write_text("build/\n", encoding="utf-8")
    (dest / "build").mkdir()
    (dest / "build" / "x.py").write_text("x", encoding="utf-8")
    (dest / "calc.py").write_text("def add(a, b):\n    return a + b\n", encoding="utf-8", newline="\n")
    d = workspace.diff(git, anchor)  # used to fail: "paths are ignored by one of your .gitignore files: build"
    assert "calc.py" in d and "build/x.py" not in d


def test_prepare_refuses_non_empty(tmp_path, fixture_repo):
    src, base = fixture_repo
    (tmp_path / "w").mkdir()
    (tmp_path / "w" / "f").write_text("x", encoding="utf-8")
    with pytest.raises(FileExistsError):
        workspace.prepare(str(src), base, tmp_path / "w")


# ---- run spec, results, outcomes

def test_prediction_format():
    row = json.loads(Prediction("i", "m", "diff").to_json())
    assert set(row) == {"instance_id", "model_name_or_path", "model_patch"}


def test_spec_rules():
    with pytest.raises(ValueError, match="container backend"):
        RunSpec(instance_ids=("a",), provider="anthropic", backend="host")
    with pytest.raises(ValueError, match="--network"):
        RunSpec(instance_ids=("a",), provider="anthropic")
    with pytest.raises(ValueError, match="one trial"):
        RunSpec(instance_ids=("a",), fake="gold", trials=2)
    s = RunSpec(instance_ids=("a",), provider="anthropic", network="jllm-eval", trials=3)
    assert s.network_mode == "model-endpoint-only" and not s.capped and RunSpec.from_dict(s.to_dict()) == s
    assert RunSpec(instance_ids=("a",), fake="gold").network_mode == "none"
    assert RunSpec(instance_ids=("a",), fake="gold", max_run_cost=1.0).capped
    assert s.mismatches(RunSpec(instance_ids=("a",), provider="anthropic", network="jllm-eval", trials=2)) == ["trials"]


def test_denied_call_is_a_setup_error():
    r = JllmResult(outcome="completed", denied=(Denial("web_fetch", "x"),), denied_count=1)
    out = _finish(r, 0)
    assert out.outcome == "setup_error" and "web_fetch" in out.error
    assert _finish(JllmResult(outcome="completed"), 0).outcome == "completed"
    assert _finish(JllmResult(outcome="failed"), 1).error == "failed/refused"


def test_usage_limit_detection():
    assert is_usage_limit(JllmResult(outcome="failed", error="HTTP 429: You have exceeded your monthly quota"), "")
    assert is_usage_limit(JllmResult(outcome="failed"), "Claude usage limit reached")
    assert not is_usage_limit(JllmResult(outcome="failed", error="HTTP 500 overloaded"), "")
    # a per-minute rate limit is retryable, not a quota stop
    assert not is_usage_limit(JllmResult(outcome="failed", error="HTTP 429 rate limit, retry after 20s"), "")
    assert is_usage_limit(JllmResult(outcome="failed", error="HTTP 429: credit balance too low"), "")
    assert not is_usage_limit(JllmResult(outcome="completed"), "usage limit reached")


def _spec(**kw):
    return RunSpec(instance_ids=("a", "b"), fake="gold", **kw)


def _state(tmp_path, spec, rows=()):
    s = RunState(tmp_path / "run.json", spec, {"date": "2026-12-01T10:00:00", "commit": "abc", "params": {}}, list(rows))
    return s


def _row(task, trial=1, passed=True, **kw):
    base = {"task_id": task, "trial": trial, "outcome": "completed", "turns": 1, "cost_usd": 0.1, "duration_ms": 1000,
            "over_cap": [], "error": None, "denied": 0, "passed": passed, "patch_bytes": 10, "patch_files": 1, "resolution": None}
    return {**base, **kw}


def test_make_row_patch_is_not_a_pass_for_setup_errors(instances_file):
    from jllm_swe.runner import Attempt

    inst = load_instances(instances_file)[0]
    ok = make_row(inst, 1, Attempt(Prediction(inst.instance_id, "m", "diff"), JllmResult(outcome="completed")), [])
    empty = make_row(inst, 1, Attempt(Prediction(inst.instance_id, "m", ""), JllmResult(outcome="completed")), [])
    bad = make_row(inst, 1, Attempt(Prediction(inst.instance_id, "m", ""), JllmResult(outcome="setup_error")), [])
    assert (ok["passed"], empty["passed"], bad["passed"]) == (True, False, None)


def test_rewrite_predictions_dedupes_in_instance_order(tmp_path):
    t = tmp_path / "trial-1"
    t.mkdir()
    lines = [Prediction("b", "m", "1"), Prediction("a", "m", "2"), Prediction("b", "m", "3")]
    (t / "predictions.jsonl").write_text("".join(p.to_json() + "\n" for p in lines), encoding="utf-8")
    rewrite_predictions(tmp_path, 1, ["a", "b", "c"])
    got = [json.loads(x) for x in (t / "predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    assert [(g["instance_id"], g["model_patch"]) for g in got] == [("a", "2"), ("b", "3")]


# ---- scoring merge

REPORT = {"resolved_ids": ["a"], "unresolved_ids": ["b"], "empty_patch_ids": ["c"], "error_ids": ["d"], "incomplete_ids": []}


def test_outcomes_from_report():
    assert outcomes_from_report(REPORT, ["a", "b", "c", "d", "e"]) == {
        "a": "resolved", "b": "unresolved", "c": "unresolved", "d": "error", "e": "error",
    }


def test_score_run_merges_into_the_summary(tmp_path):
    spec = _spec()
    run_dir = tmp_path / "res" / "swe" / "r1"
    (run_dir / "trial-1").mkdir(parents=True)
    state = RunState(run_dir / "run.json", spec, {"date": "2026-12-01T10:00:00", "commit": "abc", "params": {}}, [_row("a"), _row("b")])
    (run_dir / "trial-1" / "predictions.jsonl").write_text(
        "".join(Prediction(i, "fake/gold", "diff").to_json() + "\n" for i in ("a", "b")), encoding="utf-8"
    )

    def harness(pred, run_id, cwd, **kw):
        assert kw["ids"] == ("a", "b") and run_id == "r1-t1"
        (cwd / f"fake__gold.{run_id}.json").write_text(json.dumps({"resolved_ids": ["a"], "unresolved_ids": ["b"]}), encoding="utf-8")
        return 0

    assert score_run(state, run_dir, tmp_path / "res", 1, harness=harness)
    md = (run_dir / "summary.md").read_text(encoding="utf-8")
    assert "- Resolved: 1/2 (50.0%)" in md and "| a | resolved |" in md and "| b | unresolved |" in md
    assert RunState.load(run_dir).scored and RunState.load(run_dir).rows[0]["resolution"] == "resolved"


def test_score_run_incomplete_is_not_scored(tmp_path):
    state = _state(tmp_path, _spec(), [_row("a")])
    assert score_run(state, tmp_path, tmp_path, 1, harness=lambda *a, **k: 0) is False and not state.scored


def test_score_all_empty_skips_the_harness(tmp_path):
    spec = _spec()
    run_dir = tmp_path / "swe" / "r2"
    (run_dir / "trial-1").mkdir(parents=True)
    state = RunState(run_dir / "run.json", spec, {"date": "2026-12-01T10:00:00", "commit": "abc", "params": {}}, [_row("a"), _row("b")])
    (run_dir / "trial-1" / "predictions.jsonl").write_text(
        "".join(Prediction(i, "fake/noop", "").to_json() + "\n" for i in ("a", "b")), encoding="utf-8"
    )
    called = []
    assert score_run(state, run_dir, tmp_path, 1, harness=lambda *a, **k: called.append(1) or 0)
    assert not called and "- Resolved: 0/2" in (run_dir / "summary.md").read_text(encoding="utf-8")


def test_score_command_uses_env_cache_and_ids(tmp_path):
    cmd = score_command(tmp_path / "p.jsonl", "r", dataset="d", workers=4, ids=("a", "b"))
    assert cmd[cmd.index("--cache_level") + 1] == "env" and cmd[cmd.index("--max_workers") + 1] == "4"
    assert cmd[cmd.index("--instance_ids") + 1:] == ["a", "b"]


def test_trials_in_summary(tmp_path):
    spec = RunSpec(instance_ids=("a",), provider="x", network="n", trials=2)
    s = _state(tmp_path, spec, [_row("a", 1, True), _row("a", 2, False)])
    from jllm_eval_common.report import trial_stats

    st = trial_stats(s.task_rows())
    assert st["pass_at_k"] == 1.0 and st["pass_pow_k"] == 0.0 and st["mean"] == 0.5


# ---- plan: questions, size, estimate

def test_decide_size_non_interactive_requires_limit_or_id():
    with pytest.raises(SystemExit) as e:
        plan.decide_size(ids=None, limit=None, trials=None, fake=False, yes=False, is_interactive=False)
    assert e.value.code == 2
    assert plan.decide_size(ids=None, limit=5, trials=None, fake=False, yes=False, is_interactive=False) == (5, 1)
    assert plan.decide_size(ids=["a"], limit=None, trials=3, fake=False, yes=True, is_interactive=False) == (None, 3)
    with pytest.raises(SystemExit):
        plan.decide_size(ids=None, limit=21, trials=None, fake=False, yes=False, is_interactive=False)
    assert plan.decide_size(ids=None, limit=21, trials=None, fake=False, yes=True, is_interactive=False)[0] == 21


def test_decide_size_asks_with_defaults_and_fake_has_one_trial():
    answers = iter(["", ""])
    assert plan.decide_size(ids=None, limit=None, trials=None, fake=False, yes=False, is_interactive=True, ask=lambda _: next(answers)) == (3, 1)
    answers = iter(["7", "2"])
    assert plan.decide_size(ids=None, limit=None, trials=None, fake=False, yes=False, is_interactive=True, ask=lambda _: next(answers)) == (7, 2)
    answers = iter(["", "x"])
    assert plan.decide_size(ids=None, limit=None, trials=None, fake=True, yes=False, is_interactive=True, ask=lambda _: next(answers)) == (3, 1)
    with pytest.raises(SystemExit):
        plan.decide_size(ids=["a"], limit=None, trials=2, fake=True, yes=False, is_interactive=False)


def test_decide_size_max_without_yes_is_reasked():
    answers = iter(["30", "20", ""])
    assert plan.decide_size(ids=None, limit=None, trials=None, fake=False, yes=False, is_interactive=True, ask=lambda _: next(answers))[0] == 20


def test_confirm_default_is_no():
    assert not plan.confirm(lambda _: "") and not plan.confirm(lambda _: "n") and plan.confirm(lambda _: "y")


def test_interactive_needs_terminal(monkeypatch):
    assert not plan.interactive(yes=True) and not plan.interactive(env={"CI": "1"})


def test_estimate_uses_earlier_runs_else_rough(tmp_path):
    spec = RunSpec(instance_ids=("a", "b"), provider="anthropic", model="m", network="n", max_turns=10)
    rough = plan.estimate(spec, tmp_path, {}, "anthropic/m")
    assert rough.startswith("rough") and "PRICE_INPUT" in rough
    assert "USD" in plan.estimate(spec, tmp_path, {"input": 3.0, "output": 15.0}, "anthropic/m")
    old = tmp_path / "swe" / "old"
    old.mkdir(parents=True)
    prev = RunSpec(instance_ids=("x", "y"), provider="anthropic", model="m", network="n")
    s = RunState(old / "run.json", prev, {}, [_row("x", cost_usd=0.5), _row("y", cost_usd=1.5)])
    s.save()
    est = plan.estimate(spec, tmp_path, {}, "anthropic/m")
    assert "~2.00 USD" in est and "earlier" in est
    assert plan.estimate(RunSpec(instance_ids=("a",), fake="gold"), tmp_path, {}, "fake/gold").startswith("none")


def test_estimate_ignores_other_models_fake_and_incomplete(tmp_path):
    for name, spec, n in (
        ("other", RunSpec(instance_ids=("x",), provider="openai", model="z", network="n"), 1),
        ("fake", RunSpec(instance_ids=("x",), fake="gold"), 1),
        ("part", RunSpec(instance_ids=("x", "y"), provider="anthropic", model="m", network="n"), 1),
    ):
        d = tmp_path / "swe" / name
        d.mkdir(parents=True)
        RunState(d / "run.json", spec, {}, [_row("x", cost_usd=9.0)][:n]).save()
    assert plan.mean_cost_per_instance(tmp_path, "anthropic/m") is None


def test_summary_text_marks_caps():
    spec = RunSpec(instance_ids=("a",), fake="gold", max_task_cost=1.0)
    assert "capped" in plan.summary_text(spec, "fake/gold", "none")
    assert "cost caps:  none" in plan.summary_text(RunSpec(instance_ids=("a",), fake="gold"), "fake/gold", "none")


# ---- cli rules

def test_resume_refuses_changed_parameters():
    spec = RunSpec(instance_ids=("a", "b"), fake="gold", max_turns=7)
    ok = build_parser().parse_args(["--resume", "r", "--max-turns", "7", "--fake", "gold"])
    check_resume(ok, spec)
    for argv in (["--max-turns", "8"], ["--fake", "noop"], ["--id", "a"], ["--limit", "3"]):
        with pytest.raises(SystemExit, match="original parameters"):
            check_resume(build_parser().parse_args(["--resume", "r", *argv]), spec)


def test_bare_fake_means_gold():
    assert build_parser().parse_args(["--fake"]).fake == "gold" and build_parser().parse_args([]).fake is None


def test_keys_come_from_the_environment_only():
    spec = RunSpec(instance_ids=("a",), provider="anthropic", network="n")
    with pytest.raises(SystemExit, match="ANTHROPIC_API_KEY"):
        check_keys(spec, {})
    assert check_keys(spec, {"ANTHROPIC_API_KEY": "k", "OPENAI_API_KEY": "other"}) == {"ANTHROPIC_API_KEY": "k"}
    assert check_keys(RunSpec(instance_ids=("a",), provider="llamacpp", network="n"), {}) == {}


def test_missing_limit_without_terminal_is_an_error(monkeypatch):
    from jllm_swe import cli

    monkeypatch.setattr(cli.plan, "interactive", lambda yes=False, env=None: False)
    with pytest.raises(SystemExit) as e:
        cli.main(["--fake"])
    assert e.value.code == 2


# ---- container helpers (no daemon)

def test_instance_image_key_matches_swebench():
    assert container.instance_image_key("pallets__flask-4045") == "swebench/sweb.eval.x86_64.pallets_1776_flask-4045:latest"
    try:
        from swebench.harness.test_spec.test_spec import make_test_spec
    except Exception:  # swebench imports POSIX-only modules on Windows
        return
    raw = {
        "instance_id": "pallets__flask-4045", "repo": "pallets/flask", "base_commit": "x", "version": "2.0",
        "problem_statement": "p", "patch": "", "test_patch": "", "FAIL_TO_PASS": "[]", "PASS_TO_PASS": "[]",
        "environment_setup_commit": "x",
    }
    assert make_test_spec(raw, namespace="swebench").instance_image_key == container.instance_image_key("pallets__flask-4045")


def test_tar_stream_and_read_back():
    data = container.tar_stream(dirs=("jllm", "jllm/out"), files={"jllm/a.txt": b"hello"})
    import io
    import tarfile

    with tarfile.open(fileobj=io.BytesIO(data)) as t:
        assert [m.name for m in t.getmembers()] == ["jllm", "jllm/out", "jllm/a.txt"]
    one = container.tar_stream(files={"x": b"hi"})
    assert container.read_tar_member([one[:100], one[100:]]) == b"hi"


def test_key_env_names_and_workers():
    assert container.key_env_names("anthropic", ("PROXY_KEY",)) == ["ANTHROPIC_API_KEY", "PROXY_KEY"]
    assert container.key_env_names("ollama") == []
    assert container.propose_workers(16, 12 * 2**30) == 3 and container.propose_workers(4, 12 * 2**30) == 2
    assert container.propose_workers(2, 2 * 2**30) == 1


def test_ensure_jre_checks_the_checksum(tmp_path, monkeypatch):
    import gzip
    import io
    import tarfile

    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as t:
        info = tarfile.TarInfo("jdk-21-jre/bin/java")
        info.size = 3
        info.mode = 0o755
        t.addfile(info, io.BytesIO(b"abc"))
    gz = gzip.compress(buf.getvalue())
    src = tmp_path / "remote.tar.gz"
    src.write_bytes(gz)
    import hashlib

    good = hashlib.sha256(gz).hexdigest()
    monkeypatch.setattr(container.urllib.request, "urlretrieve", lambda url, dst: dst.write_bytes(src.read_bytes()) if hasattr(dst, "write_bytes") else None)
    jre = container.ensure_jre(tmp_path / "cache", url="https://example.invalid/jre.tar.gz", sha256=good)
    import tarfile as tf

    with tf.open(jre.tar) as t:
        assert [m.name for m in t.getmembers()] == ["jllm/jre/bin/java"]
    with pytest.raises(container.ContainerError, match="checksum"):
        container.ensure_jre(tmp_path / "cache2", url="https://example.invalid/jre.tar.gz", sha256="0" * 64)


def test_resume_refuses_a_changed_prompt_file(tmp_path):
    from jllm_swe.profile import sha256_file

    f = tmp_path / "p.md"
    f.write_text("verify", encoding="utf-8")
    spec = RunSpec(instance_ids=("a",), fake="gold", system_prompt_file=str(f), system_prompt_sha256=sha256_file(f))
    args = build_parser().parse_args(["--resume", "r"])
    check_resume(args, spec)
    f.write_text("changed", encoding="utf-8")
    with pytest.raises(SystemExit, match="system prompt file"):
        check_resume(args, spec)
    f.unlink()
    with pytest.raises(SystemExit, match="missing"):
        check_resume(args, spec)


# ---- execute(): usage limit, interrupt, workers, prompt file, worker questions (run_instance is replaced)

def _fake_jar(tmp_path):
    import zipfile

    jar = tmp_path / "x.jar"
    with zipfile.ZipFile(jar, "w") as z:
        z.writestr(profile.SYSTEM_PROMPT_RESOURCE, "prompt")
    return jar


def _insts(n):
    from jllm_swe.instances import Instance

    return [Instance(f"i{k}", "o/r", "c", "p", {}) for k in range(n)]


def _execute(tmp_path, monkeypatch, behaviour, n=3, workers=1, trials=1):
    from jllm_swe import runner

    spec = RunSpec(instance_ids=tuple(f"i{k}" for k in range(n)), provider="anthropic", network="net", trials=trials)
    env = runner.Env(jar=_fake_jar(tmp_path))
    results = tmp_path / "res"
    run_dir = results / "swe" / "r"
    state = runner.start_state(run_dir, spec, env, workers)
    monkeypatch.setattr(runner, "run_instance", behaviour)
    return runner, state, run_dir, results, env


def _ok(inst, trial, spec, env, tdir, pricing=None):
    from jllm_swe.runner import Attempt

    return Attempt(Prediction(inst.instance_id, "m", "diff"), JllmResult(outcome="completed"), "", 4, 1)


def test_execute_runs_every_instance_with_workers(tmp_path, monkeypatch):
    runner, state, run_dir, results, env = _execute(tmp_path, monkeypatch, _ok, n=6, workers=3, trials=2)
    assert runner.execute(state, _insts(6), run_dir, results, env, workers=3) == runner.EXIT_OK
    assert len(state.rows) == 12
    for t in (1, 2):
        ids = [json.loads(x)["instance_id"] for x in (run_dir / f"trial-{t}" / "predictions.jsonl").read_text(encoding="utf-8").splitlines()]
        assert ids == [f"i{k}" for k in range(6)]  # once each, in instance order
    assert "Patch: 12/12" in (results / "swe" / "r" / "summary.md").read_text(encoding="utf-8")


def test_usage_limit_stops_and_leaves_the_rest_unfinished(tmp_path, monkeypatch):
    from jllm_swe.runner import Attempt

    def behaviour(inst, trial, spec, env, tdir, pricing=None):
        if inst.instance_id == "i1":
            return Attempt(Prediction("i1", "m", "partial"), JllmResult(outcome="failed", error="HTTP 429: credit balance too low"), "")
        return _ok(inst, trial, spec, env, tdir)

    runner, state, run_dir, results, env = _execute(tmp_path, monkeypatch, behaviour)
    assert runner.execute(state, _insts(3), run_dir, results, env) == runner.EXIT_USAGE_LIMIT
    assert [r["task_id"] for r in state.rows] == ["i0"]  # the interrupted one and the rest are unfinished, partial discarded
    preds = (run_dir / "trial-1" / "predictions.jsonl").read_text(encoding="utf-8")
    assert "partial" not in preds and "i2" not in preds
    assert "incomplete (2 unfinished)" in (results / "swe" / "r" / "summary.md").read_text(encoding="utf-8")
    # resume finishes the other two and only those
    monkeypatch.setattr(runner, "run_instance", _ok)
    state2 = runner.RunState.load(run_dir)
    assert runner.execute(state2, _insts(3), run_dir, results, env) == runner.EXIT_OK
    assert sorted(r["task_id"] for r in state2.rows) == ["i0", "i1", "i2"]
    assert "Status: final" in (results / "swe" / "r" / "summary.md").read_text(encoding="utf-8")


def test_interrupt_removes_containers_and_writes_an_incomplete_summary(tmp_path, monkeypatch):
    removed = []

    class C:
        def remove(self):
            removed.append(1)

    def behaviour(inst, trial, spec, env, tdir, pricing=None):
        raise KeyboardInterrupt

    runner, state, run_dir, results, env = _execute(tmp_path, monkeypatch, behaviour, n=2)
    runner.ACTIVE.add(C())
    try:
        with pytest.raises(KeyboardInterrupt):
            runner.execute(state, _insts(2), run_dir, results, env)
    finally:
        runner.ACTIVE.clear()
    assert removed == [1]
    assert "incomplete" in (results / "swe" / "r" / "summary.md").read_text(encoding="utf-8")


def test_run_cap_leaves_instances_unfinished(tmp_path, monkeypatch):
    from jllm_swe import runner
    from jllm_swe.runner import Attempt

    def costly(inst, trial, spec, env, tdir, pricing=None):
        return Attempt(Prediction(inst.instance_id, "m", "d"), JllmResult(outcome="completed", cost_usd=5.0), "", 1, 1)

    spec = RunSpec(instance_ids=("i0", "i1", "i2"), provider="anthropic", network="net", max_run_cost=4.0)
    env = runner.Env(jar=_fake_jar(tmp_path))
    run_dir = tmp_path / "res" / "swe" / "r"
    state = runner.start_state(run_dir, spec, env, 1)
    monkeypatch.setattr(runner, "run_instance", costly)
    assert runner.execute(state, _insts(3), run_dir, tmp_path / "res", env) == runner.EXIT_INCOMPLETE
    assert len(state.rows) == 1
    assert "incomplete (2 unfinished)" in runner.write_run_summary(tmp_path / "res", run_dir, state).read_text(encoding="utf-8")


def test_prompt_file_reaches_the_cli_and_the_hashes(tmp_path):
    from jllm_swe import runner
    from jllm_swe.cli import spec_from_args

    f = tmp_path / "p.md"
    f.write_text("verify", encoding="utf-8")
    a = build_parser().parse_args(["--provider", "anthropic", "--network", "n", "--system-prompt-file", str(f)])
    spec = spec_from_args(a, ("a",), 1)
    assert spec.system_prompt_sha256 == profile.sha256_file(f) and spec.system_prompt_file == str(f.resolve())
    args = runner.make_params(spec, "/jllm/settings.json", None, "/jllm/system-prompt.md").cli_args("/testbed", "/o.json")
    assert args[args.index("--system-prompt-file") + 1] == "/jllm/system-prompt.md"
    env = runner.Env(jar=_fake_jar(tmp_path))
    plain = runner.run_info_params(RunSpec(instance_ids=("a",), provider="anthropic", network="n"), env, 1)
    with_file = runner.run_info_params(spec, env, 1)
    assert plain["sha256"]["system_prompt"] != with_file["sha256"]["system_prompt"]


def test_ask_workers_sizes_from_the_daemon(monkeypatch, capsys):
    from jllm_swe import cli

    class Client:
        def info(self):
            return {"NCPU": 16, "MemTotal": 32 * 2**30, "DockerRootDir": "/r"}

    a = build_parser().parse_args([])
    assert cli.ask_workers(False, None, a, True) == (1, 1)  # no daemon (host backend)
    assert cli.ask_workers(False, Client(), a, True) == (2, 2)  # non-interactive: 2 agent workers, 2 scoring workers
    answers = iter(["", ""])
    monkeypatch.setattr("builtins.input", lambda _="": next(answers))
    assert cli.ask_workers(True, Client(), a, True) == (2, 2)  # the defaults of the questions
    given = build_parser().parse_args(["--workers", "12"])
    assert cli.ask_workers(False, Client(), given, False)[0] == 12
    assert "WARNING" in capsys.readouterr().err  # 12 is above the 8 this daemon fits


def test_setup_failed_is_unfinished_and_retried_on_resume(tmp_path, monkeypatch):
    from jllm_swe.runner import Attempt

    calls = []

    def flaky(inst, trial, spec, env, tdir, pricing=None):
        calls.append(inst.instance_id)
        if inst.instance_id == "i1" and len(calls) <= 3:
            return Attempt(Prediction("i1", "m", ""), JllmResult(outcome="setup_failed", error="no space left on device"))
        return _ok(inst, trial, spec, env, tdir)

    runner, state, run_dir, results, env = _execute(tmp_path, monkeypatch, flaky)
    assert runner.execute(state, _insts(3), run_dir, results, env) == runner.EXIT_INCOMPLETE
    assert state.unfinished() == 1 and "incomplete (1 unfinished)" in (results / "swe" / "r" / "summary.md").read_text(encoding="utf-8")
    assert not score_run(state, run_dir, results, 1, harness=lambda *a, **k: 0)  # an incomplete run is not scored
    state2 = runner.RunState.load(run_dir)
    assert runner.execute(state2, _insts(3), run_dir, results, env) == runner.EXIT_OK
    assert calls == ["i0", "i1", "i2", "i1"]  # only the failed one ran again
    assert [r["outcome"] for r in sorted(state2.rows, key=lambda r: r["task_id"])] == ["completed"] * 3 and len(state2.rows) == 3
    ids = [json.loads(x)["instance_id"] for x in (run_dir / "trial-1" / "predictions.jsonl").read_text(encoding="utf-8").splitlines()]
    assert ids == ["i0", "i1", "i2"]


def test_run_stops_after_a_streak_of_unanswered_model_api(tmp_path, monkeypatch, capsys):
    from jllm_swe.runner import Attempt

    calls = []

    def down(inst, trial, spec, env, tdir, pricing=None):
        calls.append(inst.instance_id)
        return Attempt(Prediction(inst.instance_id, "m", ""), JllmResult(outcome="failed", error="x API call failed: no bytes"))

    runner, state, run_dir, results, env = _execute(tmp_path, monkeypatch, down, n=6)
    assert runner.execute(state, _insts(6), run_dir, results, env) == runner.EXIT_INCOMPLETE
    assert calls == ["i0", "i1", "i2"]  # the other three never started
    assert state.unfinished() == 6  # all of them run again on a resume
    assert "model API unreachable" in capsys.readouterr().out


def test_check_model_server_waits_then_gives_up():
    from jllm_swe import cli

    spec = RunSpec(instance_ids=("i0",), provider="llamacpp", base_url="http://h:1/v1", net="open")
    tries = []

    def flaky():
        tries.append(1)
        if len(tries) < 3:
            raise OSError("no bytes")

    cli.check_model_server(spec, wait_s=60, pause_s=0, probe=flaky)
    assert len(tries) == 3

    def dead():
        raise OSError("refused")

    with pytest.raises(SystemExit, match="does not answer at http://h:1/v1/models"):
        cli.check_model_server(spec, wait_s=0, pause_s=0, probe=dead)
    cli.check_model_server(RunSpec(instance_ids=("i0",), provider="anthropic", net="open"), probe=dead)  # no base url: nothing to ask


def test_unanswered_model_api_without_patch_is_unfinished():
    from jllm_swe.runner import RunState

    down = {"outcome": "failed", "error": "llamacpp API call failed: HTTP/1.1 header parser received no bytes", "patch_bytes": 0}
    assert not RunState.is_final(down)
    assert RunState.is_final({**down, "patch_bytes": 120})  # work was done: its result stands
    assert RunState.is_final({"outcome": "failed", "error": "boom", "patch_bytes": 0})
    assert RunState.is_final({"outcome": "completed", "error": None, "patch_bytes": 0})


def test_check_free_disk_refuses_a_full_docker_root(monkeypatch):
    from jllm_swe import cli

    class Client:
        def info(self):
            return {"NCPU": 4, "MemTotal": 2**34, "DockerRootDir": "/r"}

    monkeypatch.setattr(cli.container, "free_disk_gb", lambda c, root: 0.0)
    with pytest.raises(SystemExit, match="free space first"):
        cli.check_free_disk(Client())
    monkeypatch.setattr(cli.container, "free_disk_gb", lambda c, root: 50.0)
    cli.check_free_disk(Client())
    monkeypatch.setattr(cli.container, "free_disk_gb", lambda c, root: None)  # unknown: do not block
    cli.check_free_disk(Client())


def test_pull_reports_the_stream_error(monkeypatch):
    import docker

    class Images:
        def get(self, key):
            raise docker.errors.ImageNotFound("x")

    class Api:
        def pull(self, repo, tag=None, stream=True, decode=True):
            yield {"status": "Downloading"}
            yield {"error": "failed to register layer: no space left on device"}

    class Client:
        images = Images()
        api = Api()

    with pytest.raises(container.ContainerError, match="no space left on device"):
        container.ensure_image(Client(), "sympy__sympy-12419")


def test_open_net_needs_no_network_and_defaults_to_bridge() -> None:
    s = RunSpec(instance_ids=("a",), provider="anthropic", net="open")
    assert s.container_network == "bridge" and "not isolated" in s.network_mode and RunSpec.from_dict(s.to_dict()) == s
    assert RunSpec(instance_ids=("a",), provider="anthropic", net="open", network="mynet").container_network == "mynet"
    assert RunSpec(instance_ids=("a",), provider="anthropic", network="n").container_network == "n"
    assert RunSpec(instance_ids=("a",), fake="gold", net="open").container_network is None
    with pytest.raises(ValueError, match="--network"):
        RunSpec(instance_ids=("a",), provider="anthropic")
    with pytest.raises(ValueError, match="net"):
        RunSpec(instance_ids=("a",), provider="anthropic", net="x", network="n")


def test_ask_net() -> None:
    from jllm_swe.plan import ask_net

    answers = iter(["maybe", "open"])
    assert ask_net(lambda _: next(answers)) == "open"
    assert ask_net(lambda _: "") == "closed"


def test_remove_image_is_best_effort() -> None:
    from jllm_swe import container

    class Images:
        def __init__(self, fail): self.fail, self.removed = fail, []
        def remove(self, key, force=False):
            if self.fail: raise RuntimeError("in use")
            self.removed.append((key, force))

    ok = type("C", (), {"images": Images(False)})()
    container.remove_image(ok, "django__django-11790")
    assert ok.images.removed == [(container.instance_image_key("django__django-11790"), False)]
    container.remove_image(type("C", (), {"images": Images(True)})(), "x")  # no exception


def test_prune_images_defaults_on() -> None:
    assert build_parser().parse_args([]).prune_images is True
    assert build_parser().parse_args(["--no-prune-images"]).prune_images is False


def test_priced_fills_a_zero_cost_from_tokens() -> None:
    from jllm_eval_common.result import JllmResult, Usage

    r = JllmResult(outcome="completed", usage=Usage(input=1_000_000, output=1_000_000, cache_read=1_000_000, cache_creation=1_000_000))
    p = {"input": 0.1, "output": 0.5, "cache-read": 0.01, "cache-write": 0.125}
    from jllm_swe import runner
    assert abs(runner.priced(r, p).cost_usd - 0.735) < 1e-9
    assert runner.priced(r, {}).cost_usd == 0.0
    from dataclasses import replace
    assert runner.priced(replace(r, cost_usd=1.5), p).cost_usd == 1.5  # a cost the CLI reported stays
