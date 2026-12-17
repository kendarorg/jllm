# eval

Evaluation tooling for jllm: an in-process suite that tests the harness features, and runners that put the unchanged
harness through public agent benchmarks.

## Parts

| Folder | What it is | Built with |
|---|---|---|
| [`jllm-eval-runner/`](jllm-eval-runner/README.md) | Local web page that runs everything below (forms for the options, one job at a time, logs, resume) and shows the results. Start: `eval/jllm-eval-runner/run.ps1` or `run.sh`. | Maven (`eval` profile) |
| [`jllm-eval/`](jllm-eval/README.md) | In-process suite: one suite per harness feature, graded by deterministic checks and an LLM judge. | Maven (`eval` profile) |
| [`jllm-harness-bench/`](jllm-harness-bench/README.md) | harness-bench runs (software-engineering tasks; jllm, opencode and mini agents; trials, batches, resume): the pin and the benchmark profile. | Java (eval runner) |
| [`jllm-swe/`](jllm-swe/README.md) | SWE-bench runs (jllm in the instance containers; mini-SWE-agent and opencode reference runs; batches, resume): the benchmark profile and the official harness project. | Java (eval runner); `uv` for the harness |
| `results/` | Raw benchmark output. Git-ignored; only Markdown summaries are tracked. | - |

`jllm-eval` and `jllm-eval-runner` are the Maven modules. Benchmark runners drive the shaded `jllm-cli` jar: `JLLM_CLI_JAR` when set,
otherwise `jllm-cli/target/jllm-cli-*-jllm.jar` (build it with `mvn -pl jllm-cli -am package`).

## When to use which

- **jllm-eval**: to check that a harness feature (agent loop, permissions, hooks, compaction, plugins, ...) works with a
  given model, or that a change did not make a feature worse. Results and history in `jllm-eval/eval-results/`.
  ```
  mvn -Peval -pl eval/jllm-eval -am test -Dgroups=unit      # no model needed
  ```
  Real model: the **jllm-eval** page of the runner, presets in `jllm-eval/presets/`.
- **jllm-harness-bench**, **jllm-swe**: public benchmarks (harness-bench, SWE-bench) with the jllm harness and other
  agents on the same tasks. Run from the runner pages; results in `results/` and `index.md`. The runs write only raw
  data (`run.json` with a `report` object); the eval runner renders `summary.md`, the totals and the indexes.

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
- Raw output goes to `results/` (git-ignored); commit only the Markdown summaries.
- `index.md` and `results.json` are written only when a run is complete (the runner's Reports page), never during a run.
