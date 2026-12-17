# jllm-harness-bench

Runner for [Qihoo360/harness-bench](https://github.com/Qihoo360/harness-bench) (pin in `UPSTREAM`) with the unchanged
jllm harness as one more harness image. Scope: the **Software Engineering** domain (88 of the 274 general tasks, 71 of them
runnable here). Other agents for the same tasks: `--agent opencode`, `--agent mini`. Plan and decisions:
[plans/harnessbench.md](../../plans/harnessbench.md).

**Status:** the runner covers trials, batches with a total file, terminal questions with a cost estimate, usage-limit stop
(exit 75) and resume. Real Haiku runs exist from 2026-12-15 (see `eval/index.md`); the 2026-12-16 changes (trials, batches,
resume checks, `--score-workers`) are not yet exercised on a Docker daemon.

```
cd eval/jllm-harness-bench
uv run python -m jllm_harness_bench.cli --list                          # the 71 runnable task ids
uv run python -m jllm_harness_bench.cli --fake --limit 1                # no model: scores 0, proves the plumbing
$env:ANTHROPIC_API_KEY = "..."
uv run python -m jllm_harness_bench.cli --provider anthropic --model claude-haiku-5-5 --limit 3
uv run python -m jllm_harness_bench.cli --provider anthropic --model claude-haiku-5-5 --all --yes   # 71 tasks, batches of 5
uv run python -m jllm_harness_bench.cli --resume <RUN_ID>               # unfinished tasks and trials, original parameters
uv run python -m pytest tests                                           # no network, Docker or LLM
```

- **Size:** `--limit N`, `--id ID` (repeatable) or `--all`. On a terminal the runner asks what is missing, prints the plan
  with a cost estimate (from earlier final runs of the same model, else a labelled rough guess) and asks `Continue? [y/N]`.
  Without a terminal or with `--yes` one of the size options is required; more than 20 tasks needs `--yes`.
- **Trials:** `--trials N` (fake runs: 1). Summary has mean, pass@k and pass^k.
- **Batches:** `--all` runs in batches of `--batch-size` tasks (default 5, `0` = one run). Batch `k` is `<stamp>-bNN`; a batch
  that raises is retried once, then listed. `<stamp>-total.md` and the index row are written when every batch is done.
- **Workers:** `--workers N` task containers (default 2; asked on a terminal, proposed from the daemon size).
  `--score-workers N` caps the grader containers running at once.
- **Caps:** `--max-task-cost`, `--max-run-cost`, opt-in. A capped run is marked and is never a benchmark result.
- **Usage limit:** a provider quota/usage refusal (not a per-minute rate limit) stops the run with exit 75, the refused
  trial unrecorded; `--resume` runs it again.
- **Exit codes:** 0 ok, 1 a task not scored, 2 bad options, 3 unfinished, 75 usage limit, 130 interrupted.
- **Resume:** the run's parameters are stored in `run.json`; a resume refuses any explicitly different option.
- **Prices:** `PRICE_INPUT`, `PRICE_OUTPUT`, `PRICE_CACHE_READ`, `PRICE_CACHE_WRITE` (USD per million tokens) give the cost.
- **Daemon:** `DOCKER_HOST` or the local daemon (`jllm_eval_common.dockerhost`); it must be x86_64 (the benchmark images are).
  Not implemented: a requests-per-minute pacer in front of the model endpoint (use fewer workers for a rate-limited key).

`.jllm/` (the harness history in the project dir) is dropped from the final workspace before grading, as in `jllm-swe`.
Upstream is cloned to `.downloaded-libs/harness-bench` (git-ignored, never modified).
