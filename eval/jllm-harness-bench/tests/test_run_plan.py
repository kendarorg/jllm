"""Size, resume, batch and exit-code rules of the runner. No network, Docker or LLM."""

import pytest
from jllm_eval_common.result import JllmResult

from jllm_harness_bench import cli, plan, trial


def spec(**over):
    base = {"task_ids": ["A-1", "A-2", "A-3", "A-4", "A-5", "A-6", "A-7"], "trials": 2, "batch_size": 5, "fake": False,
            "provider": "anthropic", "model": "claude-haiku-5-5", "domain": "Software Engineering", "agent": "jllm",
            "max_turns": 50, "timeout": None, "memory": "4g", "cpus": 2.0, "xmx": "1g", "max_task_cost": None,
            "max_run_cost": None, "thinking": None, "base_url": None, "opencode_version": None}
    return {**base, **over}


@pytest.mark.parametrize(
    ("kwargs", "expected"),
    [
        ({"ids": ["A-1", "A-2"], "limit": None, "take_all": False}, 2),
        ({"ids": None, "limit": 3, "take_all": False}, 3),
        ({"ids": None, "limit": None, "take_all": True}, 10),
    ],
)
def test_decide_tasks_by_mode(kwargs, expected):
    assert plan.decide_tasks(**kwargs, available=10, yes=False, is_interactive=False) == expected


def test_decide_tasks_refuses_without_a_mode():
    with pytest.raises(plan.PlanError, match="never takes every task"):
        plan.decide_tasks(ids=None, limit=None, take_all=False, available=10, yes=False, is_interactive=False)


def test_decide_tasks_refuses_two_modes():
    with pytest.raises(plan.PlanError, match="one of"):
        plan.decide_tasks(ids=["A-1"], limit=2, take_all=False, available=10, yes=False, is_interactive=False)


def test_more_than_twenty_tasks_need_yes():
    with pytest.raises(plan.PlanError, match="needs --yes"):
        plan.decide_tasks(ids=None, limit=None, take_all=True, available=30, yes=False, is_interactive=False)
    assert plan.decide_tasks(ids=None, limit=None, take_all=True, available=30, yes=True, is_interactive=False) == 30


def test_interactive_default_is_three_tasks():
    assert plan.decide_tasks(ids=None, limit=None, take_all=False, available=10, yes=False, is_interactive=True,
                             ask=lambda _: "") == 3


def test_fake_runs_have_one_trial():
    assert plan.decide_trials(trials=None, fake=True, is_interactive=False) == 1
    with pytest.raises(plan.PlanError, match="one trial"):
        plan.decide_trials(trials=2, fake=True, is_interactive=False)


def test_decide_workers_uses_the_default_without_a_terminal():
    assert plan.decide_workers(workers=None, proposal=6, is_interactive=False) == plan.DEFAULT_WORKERS


def test_estimate_is_none_for_fake():
    assert plan.estimate(3, 50, {}, "fake", None, True) == "none (fake provider)"


def test_estimate_from_earlier_final_runs(tmp_path):
    run = tmp_path / "run-a"
    run.mkdir()
    (run / "summary.md").write_text(
        "# harness-bench run run-a\n\n- Status: final\n- Model: anthropic/claude-haiku-5-5\n"
        "- Passed: 1/2 (50.0%)\n- Cost: 1.0000 USD (0.5000 per task)\n",
        encoding="utf-8",
    )
    line = plan.estimate(4, 50, {}, "anthropic/claude-haiku-5-5", tmp_path, False)
    assert line.startswith("~2.00 USD (0.5000 per task")


def test_estimate_ignores_capped_runs(tmp_path):
    run = tmp_path / "run-b"
    run.mkdir()
    (run / "summary.md").write_text(
        "- Status: capped (not a benchmark result)\n- Model: anthropic/claude-haiku-5-5\n- Passed: 1/2\n- Cost: 9.0000 USD\n",
        encoding="utf-8",
    )
    assert plan.mean_cost_per_task(tmp_path, "anthropic/claude-haiku-5-5") is None


def test_batches_take_tasks_with_all_their_trials():
    batches = cli.plan_batches(spec(), "20260101-000000")
    assert [run for run, _ in batches] == ["20260101-000000-b01", "20260101-000000-b02"]
    first, second = (units for _, units in batches)
    assert len(first) == 10 and len(second) == 4
    assert {tid for _, tid in first} == {"A-1", "A-2", "A-3", "A-4", "A-5"}
    assert {t for t, _ in first} == {1, 2}


def test_all_units_are_trial_major_over_every_task():
    assert cli.all_units(spec(task_ids=["A-1", "A-2"], trials=2)) == [(1, "A-1"), (1, "A-2"), (2, "A-1"), (2, "A-2")]


def test_resume_refuses_a_changed_model():
    args = cli.parser().parse_args(["--resume", "r", "--model", "other"])
    assert cli.resume_conflicts(args, spec()) == ["--model"]


def test_resume_accepts_the_original_parameters():
    args = cli.parser().parse_args(["--resume", "r", "--provider", "anthropic", "--model", "claude-haiku-5-5", "--workers", "4"])
    assert cli.resume_conflicts(args, spec()) == []


def test_resume_refuses_a_different_task_list():
    args = cli.parser().parse_args(["--resume", "r", "--id", "A-9"])
    assert cli.resume_conflicts(args, spec()) == ["--id"]


@pytest.mark.parametrize(
    ("usage", "unfinished", "errors", "code"),
    [
        (True, 2, True, 75),
        (False, 1, True, 3),
        (False, 0, True, 1),
        (False, 0, False, 0),
    ],
)
def test_exit_code_precedence(usage, unfinished, errors, code):
    rows = [cli.TaskRow("A-1", None if errors else True, "setup_failed")] if errors else []
    assert cli.exit_code(usage, unfinished, rows) == code


@pytest.mark.parametrize(
    ("result", "stderr", "expected"),
    [
        (JllmResult(outcome="error", error="You have reached your usage limit"), "", True),
        (JllmResult(outcome="error", error="429 insufficient_quota"), "", True),
        (JllmResult(outcome="error", error="429 rate limit, retry later"), "", False),
        (JllmResult(outcome="completed"), "usage limit", False),
        (JllmResult(outcome="error"), "credit balance is too low", True),
    ],
)
def test_usage_limit_detection(result, stderr, expected):
    assert trial.is_usage_limit(result, stderr) is expected


def test_estimate_ignores_zero_cost_runs(tmp_path):
    run = tmp_path / "run-c"
    run.mkdir()
    (run / "summary.md").write_text(
        "- Status: final\n- Model: anthropic/claude-haiku-5-5\n- Passed: 3/3\n- Cost: 0.0000 USD\n", encoding="utf-8"
    )
    assert plan.mean_cost_per_task(tmp_path, "anthropic/claude-haiku-5-5") is None
