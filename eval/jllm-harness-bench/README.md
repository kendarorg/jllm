# jllm-harness-bench

Runner for [Qihoo360/harness-bench](https://github.com/Qihoo360/harness-bench) (pin in `UPSTREAM`) with the unchanged
jllm harness as one more harness image. Scope: the **Software Engineering** domain (88 of the 274 general tasks). Plan and
decisions: [plans/harnessbench.md](../../plans/harnessbench.md).

**Status:** fake run verified end to end on the remote daemon (agent container, upstream grader, report); no real-model run yet.
71 of the 88 tasks run (no hook module, Dockerfile overlay or semantic judge; `--list`). Not built: terminal questions with a
cost estimate, batching, several trials, `--score-workers`.

```
cd eval/jllm-harness-bench
python -m jllm_harness_bench.cli --list
python -m jllm_harness_bench.cli --fake --limit 1                       # no model: scores 0, proves the plumbing
$env:JLLM_CLI_JAR = "..\..\jllm-cli\target\jllm-cli-3.0.0-jllm.jar"   # else the newest jar in jllm-cli/target; built with mvn (tests skipped) when missing
$env:ANTHROPIC_API_KEY = "..."
python -m jllm_harness_bench.cli --provider anthropic --model claude-haiku-5-5 --limit 3
python -m pytest tests                                                  # no network, Docker or LLM
```

`.jllm/` (the harness history in the project dir) is dropped from the final workspace before grading, as in `jllm-swe`.
Upstream is cloned to `.downloaded-libs/harness-bench` (git-ignored, never modified).
