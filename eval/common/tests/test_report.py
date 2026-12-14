from jllm_eval_common.mainindex import record_run
from jllm_eval_common.report import RunInfo, TaskRow, render_summary, totals, trial_stats, write_summary


def rows():
    return [
        TaskRow("b", passed=True, outcome="completed", turns=3, cost_usd=0.5, duration_ms=60000),
        TaskRow("a", passed=True, outcome="completed", turns=9, cost_usd=2.5, over_cap=("cost 2.5 > cap 2",)),
        TaskRow("c", passed=False, outcome="max_turns", turns=50, cost_usd=1.0),
        TaskRow("d", passed=None, outcome="missing", error="container failed | x"),
    ]


def info(run_id="r1", date="2026-11-20T10:00:00"):
    return RunInfo("swe", run_id, date, "anthropic/claude-sonnet-5-5", "abc123def4567890", {"limits": {"max_turns": 50}})


def test_totals_count_over_cap_as_fail():
    t = totals(rows())
    assert (t.tasks, t.passed, t.over_cap, t.errors) == (4, 1, 1, 1)
    assert t.cost_usd == 4.0 and t.pass_rate == 0.25


def test_render_summary():
    md = render_summary(info(), rows())
    assert "Passed: 1/4 (25.0%)" in md
    assert "| limits.max_turns | 50 |" in md
    assert "| a | fail | completed | 9 | 2.5000 |" in md
    assert "| d | error | missing |" in md
    assert "container failed \\| x" in md


def test_index_upserts_and_sorts(tmp_path):
    write_summary(tmp_path, info("r1", "2026-11-20T10:00:00"), rows())
    write_summary(tmp_path, info("r2", "2026-11-22T10:00:00"), rows()[:1])
    write_summary(tmp_path, info("r1", "2026-11-20T10:00:00"), rows()[:2])
    index = (tmp_path / "swe" / "index.md").read_text(encoding="utf-8")
    data = [line for line in index.splitlines() if "](" in line]
    assert len(data) == 2
    assert "[r2](r2/summary.md)" in data[0]
    assert "| 1/2 |" in data[1]
    assert (tmp_path / "swe" / "r1" / "summary.md").is_file()


def test_label_status_and_setup_errors():
    rs = [
        TaskRow("a", True, "completed", patch_bytes=120, patch_files=2),
        TaskRow("b", False, "completed", patch_bytes=0, patch_files=0),
        TaskRow("c", None, "setup_error", denied=2, error="denied: web_fetch"),
    ]
    md = render_summary(RunInfo("swe", "r", "2026-11-20T10:00:00", "m", "abc", label="Patch", unfinished=1), rs)
    assert "- Status: incomplete (1 unfinished)" in md
    assert "- Patch: 1/3" in md and "| a | patch |" in md and "| b | empty |" in md
    assert "120 B / 2 files" in md and "Setup errors: c#1 (denied: web_fetch)" in md


def test_fake_and_capped_status_and_no_index(tmp_path):
    base = dict(benchmark="swe", run_id="f", date="2026-11-20T10:00:00", model="fake/gold", commit="abc")
    assert RunInfo(**base, fake=True).status.startswith("fake")
    assert RunInfo(**base, capped=True).status.startswith("capped")
    write_summary(tmp_path, RunInfo(**base, fake=True), rows())
    assert (tmp_path / "swe" / "f" / "summary.md").is_file() and not (tmp_path / "swe" / "index.md").exists()


def test_trial_stats():
    rs = [
        TaskRow("a", True, "c", trial=1), TaskRow("a", False, "c", trial=2),
        TaskRow("b", True, "c", trial=1), TaskRow("b", True, "c", trial=2),
        TaskRow("c", False, "c", trial=1), TaskRow("c", False, "c", trial=2),
    ]
    s = trial_stats(rs)
    assert s["k"] == 2 and s["mean"] == 0.5 and abs(s["pass_at_k"] - 2 / 3) < 1e-9 and abs(s["pass_pow_k"] - 1 / 3) < 1e-9
    assert trial_stats(rows()) is None
    assert "pass@2" in render_summary(info(), rs) and "a#2" in render_summary(info(), rs)


def test_index_collapses_batches_into_one_row(tmp_path):
    tmp_path = tmp_path / "results"
    write_summary(tmp_path, info("20261120-100000-b01"), rows()[:2])  # 1/2 (one over cap)
    write_summary(tmp_path, info("20261120-100000-b02"), rows()[2:3])  # 0/1
    assert not (tmp_path / "swe" / "index.md").exists() and not (tmp_path.parent / "results.json").exists()  # batches write no index
    write_summary(tmp_path, info("other", "2026-11-19T10:00:00"), rows()[:1])
    record_run(tmp_path, "swe", "20261120-100000")
    data = [line for line in (tmp_path / "swe" / "index.md").read_text(encoding="utf-8").splitlines() if "](" in line]
    assert len(data) == 2
    assert "[20261120-100000](20261120-100000-b01/summary.md) (2 batches)" in data[0] and "| 1/3 |" in data[0]
    assert "[other](other/summary.md)" in data[1]


def test_tokens_in_summary_and_index(tmp_path):
    rs = [TaskRow("a", True, "completed", tokens_in=10, tokens_out=500, cache_read=20_000, cache_write=1_000),
          TaskRow("b", False, "completed", tokens_in=10, tokens_out=300, cache_read=30_000)]
    write_summary(tmp_path, info("20261120-100000-b01"), rs)
    record_run(tmp_path, "swe", "20261120-100000")
    assert "- Tokens: 51820 total, 25910 per task (input 20, output 800, cache read 50000, cache write 1000)" in render_summary(info(), rs)
    row = [x for x in (tmp_path / "swe" / "index.md").read_text(encoding="utf-8").splitlines() if "](" in x][0]
    assert "| 51.8k | 25.9k |" in row


def test_main_index_collapses_harnesses(tmp_path):
    from jllm_eval_common.mainindex import write_main_index

    write_summary(tmp_path, info("20261120-100000-b01"), [TaskRow("a", True, "completed", tokens_out=1000)])
    record_run(tmp_path, "swe", "20261120-100000")
    b = tmp_path / "mini" / "20261121-090000" / "batch-01"
    b.mkdir(parents=True)
    (b / "summary.md").write_text("# x\n\n- Model: m\n- Resolved: 3/5 (60.0%)\n- Tokens: 5000 total, 1000 per instance ({})\n", encoding="utf-8")
    text = write_main_index(tmp_path, tmp_path / "main.md").read_text(encoding="utf-8")
    data = [x for x in text.splitlines() if x.startswith("| 2")]
    assert len(data) == 2
    assert "| mini-swe-agent | [20261121-090000](results/mini/20261121-090000/batch-01/summary.md) (1 batches) | m | final | 3/5 | 60.0% | - | - | 5.0k | 1.0k |" in data[0]
    assert "| jllm | [20261120-100000](results/swe/" in data[1]


def test_main_index_keeps_notes(tmp_path):
    from jllm_eval_common.mainindex import write_main_index

    write_summary(tmp_path, info("r1"), rows()[:1])
    out = tmp_path / "main.md"
    write_main_index(tmp_path, out)
    out.write_text(out.read_text(encoding="utf-8") + "\n## Notes\n\n- kept\n", encoding="utf-8")
    assert write_main_index(tmp_path, out).read_text(encoding="utf-8").rstrip().endswith("- kept")


def test_results_json_is_appended_once_per_finished_run(tmp_path):
    import json

    results = tmp_path / "results"
    for n in (1, 2):
        write_summary(results, info(f"20261120-100000-b0{n}"), rows()[:1])
    out = tmp_path / "results.json"
    assert not out.exists() and not (tmp_path / "index.md").exists()  # batches write neither file
    assert record_run(results, "swe", "20261120-100000")
    lines = out.read_text(encoding="utf-8").splitlines()
    rec = json.loads(lines[0])
    assert len(lines) == 1 and rec["run"] == "20261120-100000" and rec["harness"] == "jllm" and rec["total"] == 2
