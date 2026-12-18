# eval

Evaluation tooling for jllm: an in-process suite that tests the harness features, and runners that put the unchanged
harness through public agent benchmarks.

## Parts

| Folder | What it is | Built with |
|---|---|---|
| [`../wizards/jllm-eval-runner/`](../wizards/jllm-eval-runner/README.md) | Local web page that runs everything below (forms for the options, one job at a time, logs, resume) and shows the results. Start: `wizards/run-eval-runner.ps1` or `.sh`. | Maven (`eval` profile) |
| [`jllm-eval/`](jllm-eval/README.md) | In-process suite: one suite per harness feature, graded by deterministic checks and an LLM judge. | Maven (`eval` profile) |
| [`jllm-harness-bench/`](jllm-harness-bench/README.md) | harness-bench runs (software-engineering tasks; jllm, opencode and mini agents; trials, batches, resume): the pin and the benchmark profile. | Java (eval runner) |
| [`jllm-swe/`](jllm-swe/README.md) | SWE-bench runs (jllm in the instance containers; mini-SWE-agent and opencode reference runs; batches, resume): the benchmark profile and the official harness project. | Java (eval runner); `uv` for the harness |
| `data/` | The tracked results of every eval: one line per run, one line per task result (see [Results](#results)). | - |
| `results/` | Raw benchmark output, summaries and totals included. Git-ignored. | - |

`jllm-eval` and `jllm-eval-runner` are the Maven modules. Benchmark runners drive the shaded `jllm-cli` jar: `JLLM_CLI_JAR` when set,
otherwise `jllm-cli/target/jllm-cli-*-jllm.jar` (build it with `mvn -pl jllm-cli -am package`).

## When to use which

- **jllm-eval**: to check that a harness feature (agent loop, permissions, hooks, compaction, plugins, ...) works with a
  given model, or that a change did not make a feature worse. Run folders and reports in `jllm-eval/eval-results/`
  (git-ignored); a run made from the runner is recorded in `data/`.
  ```
  mvn -Peval -pl eval/jllm-eval -am test -Dgroups=unit      # no model needed
  ```
  Real model: the **jllm-eval** page of the runner, presets in `jllm-eval/presets/`.
- **jllm-harness-bench**, **jllm-swe**: public benchmarks (harness-bench, SWE-bench) with the jllm harness and other
  agents on the same tasks. Run from the runner pages; results in `data/` and `index.md`. The runs write only raw
  data (`run.json` with a `report` object); the eval runner renders `summary.md` and the totals (git-ignored) and records
  a finished run in `data/`.

## Results

Every eval (`harness-bench`, `swe-bench`: jllm, mini-SWE-agent and opencode on the same instances, `jllm-eval`) keeps its
results in `data/`, in one format, written by the eval runner when a run is complete:

| File | What it holds |
|---|---|
| `data/<eval>.jsonl` | A `meta` line (`next_note`), then one line per run: id (the start stamp), date, harness, model, commits, status (`inconsistent (...)` when the batches of a run differ in harness, model, label or a setting), parameters, totals (with `duration_s`, the wall clock of the run or of its batches summed, and the averages `avg_task_s` and `tokens_per_task` over the task results that ran), its raw output paths and runner jobs, the `detail` flag and the note. |
| `data/<yyyy><A\|B>.<eval>.detail.jsonl` | One line per task result of the runs started in that half-year (A: January to June, B: July to December): task, trial, result (`pass`, `fail`, `error`), outcome, turns, cost, duration, tokens, eval-specific `extra` fields (harness-bench: thinking, `calls`, `calls_with_usage` and the harness's own `harness_usage`); a jllm-eval case counts its trials (`trials`, `passes`). |

One JSON object per line; a run is added, replaced or removed whole. `.gitattributes` merges these files with
`merge=union`, so two branches that both add runs merge without a conflict.

Generated from them, never edited by hand:

- `index.md`: one row per run of every eval, newest first;
- `data/<eval>/index.md`: one row per run of the eval;
- `data/<eval>/tasks.md`: the failure rate of every task (and, for jllm-eval, of every feature group) per harness and
  model over the final runs, with a 95% Wilson interval;
- `data/<eval>/runs/<id>.md`: parameters and task table of a run whose `detail` flag is set;
- `data/<eval>/notes/<n>.md`: the Markdown note of a run, numbered per eval (a number is never given out again).

The runner's **Runs** page lists the recorded runs and sets the detail flag, writes notes, rebuilds a run from its raw
output (when that is on this machine) and deletes a run: its lines, its pages, its raw output and the files of the
runner jobs that produced it.

## Python tooling

The only Python on the host is third-party: the official SWE-bench harness (project `jllm-swe/`, run by the eval runner
with [uv](https://docs.astral.sh/uv/); `jllm-swe/winshim/` makes it work on Windows) and mini-SWE-agent (`uv tool run`).
Everything else runs in Java or inside the containers.

```
cd eval/jllm-swe
uv sync              # create .venv and install the locked dependencies
uv run pytest        # tests: no network, Docker or LLM
```

Python 3.10 or later.

## Rules

- Never run benchmark jobs while a model eval (`jllm-eval` against a real model) is running,
  and the other way round: they share rate limits, local model servers and machine resources, and skew each other's
  results.
- Raw output goes to `results/` (git-ignored); the tracked results are `data/` and the pages generated from it.
- `data/` and `index.md` are written only when a run is complete (or from the runner's Runs and Reports pages), never
  during a run.
