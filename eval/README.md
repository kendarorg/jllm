# eval

Evaluation tooling for jllm: an in-process suite that tests the harness features, and runners that put the unchanged
harness through public agent benchmarks.

## User guide: your own results

For measuring your own model or setup. No code to write.

### Once

1. Install JDK 21 or later, Maven and git. The two benchmarks also need Docker (x86_64 daemon); SWE-bench also needs
   [uv](https://docs.astral.sh/uv/).
2. Run `dev/setup.ps1` (Windows) or `dev/setup.sh`.
3. Start the runner: `.\dev\run-eval-runner.ps1` or `dev/run-eval-runner.sh`.
4. **Environment** page: enter your API key (needs API credit, a Claude subscription is not enough). Optionally the
   `PRICE_*` values, to get costs, and `DOCKER_HOST`.
5. **Checks** page: everything you need is green; build the jllm-cli jar there (for the benchmarks).

### jllm-eval: do the harness features work with my model

1. **Environment** page: choose an active preset close to your setup (for example `anthropic.env`).
2. **jllm-eval** page: set provider, model and base address of the target and of the judge. For a local server use
   `ollama` or `llamacpp`.
3. Set **Test groups** to `smoke` for a first try, then `all` with `TRIALS` 4 and `MAX_TRIALS` 4 for a result to keep.
4. To compare later runs with this one, set **Store as baseline** to `1` (see [Baselines](#baselines-jllm-eval)).

### harness-bench and SWE-bench: how well does it solve tasks

1. Open the **harness-bench** or **SWE-bench** page. **What to run**: `jllm` (add `opencode` or `mini` to compare).
2. Set provider and model.
3. **Network**: `open` is the simple choice; the agent then has internet access and the run is marked not isolated.
   For an isolated run keep `closed` and give an internal Docker network (see
   [jllm-swe](jllm-swe/README.md#safety-and-fixed-profile)).
4. First check the machinery without a model: run `reference` (every task must pass) and `fake` (every task must fail).
5. Then a small run: **First N** 5, **Trials** 1. It shows the cost and time per task.
6. Then your real run: a larger N with **Trials** 3.

harness-bench is marked as not yet validated on a Docker daemon or a real model
([status](jllm-harness-bench/README.md)). SWE-bench images are large: keep free disk space.

A run that stops (usage limit, error) is continued with **Resume run** on the same page.

### Getting consistent results

- Save your form as a preset (sidebar **Save**) and reuse it.
- Change one thing at a time: model, thinking, temperature, context, turns, network, task list or number of trials.
- Use the same First N (or ids) and, for harness-bench, the same **Levels**.
- Use at least 3 trials; one trial is mostly noise. Prefer the pass rate over a single run's score.
- Run one eval at a time, and keep other load off the machine and the model server.

### Reading the results

- **Results** page, or `eval/index.md`: one row per run.
- `eval/data/<eval>/tasks.md`: failure rate per task, per harness and model.
- **Runs** page: add a note to mark your runs, and delete the ones you do not want.

`eval/data` is tracked by git and already holds the project's own runs; yours are added to it. Because it is tracked,
a recorded run leaves the working tree modified: commit it (locally is enough) before storing a jllm-eval baseline.

## Parts

| Folder | What it is | Built with |
|---|---|---|
| [`../wizards/jllm-eval-runner/`](../wizards/jllm-eval-runner/README.md) | Local web page that runs everything below (forms for the options, one job at a time, logs, resume) and shows the results. Start: `dev/run-eval-runner.ps1` or `.sh`. | Maven (`eval` profile) |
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
  Real model: the **jllm-eval** page of the runner, presets in `presets/`.
- **jllm-harness-bench**, **jllm-swe**: public benchmarks (harness-bench, SWE-bench) with the jllm harness and other
  agents on the same tasks. Run from the runner pages; results in `data/` and `index.md`. The runs write only raw
  data (`run.json` with a `report` object); the eval runner renders `summary.md` and the totals (git-ignored) and records
  a finished run in `data/`.

## Creating an eval case

This applies to `jllm-eval`. Its cases are Java code under
`jllm-eval/src/test/java/org/kendar/llm/eval/suite/`. Start from `suite/examples/` (`ExampleToolEvalTest`,
`ExampleStrategyEvalTest`) or from an existing `*CasesTest`.

1. **Pick the feature.** Each feature has a numbered heading in [`jllm-eval/FEATURES.md`](jllm-eval/FEATURES.md) and a
   constant in `suite/Suite.java` (`HOOKS = "1.12-hooks"`). For a new feature, add both. A feature `1.x` or `2.x`
   without cases must be listed with the reason in `Suite.NOT_COVERED`.
2. **Write the case** in the `cases()` list of the feature's class:
   ```java
   smoke(HOOKS, "pre-tool-deny")                       // or full(...)
           .harness(b -> b.hook(HookEvent.PRE_TOOL, ctx ->
                   "write_file".equals(ctx.tool()) ? HookResult.deny("writes are frozen") : HookResult.allow()))
           .user("Create a file named a.txt containing hello")
           .check(fileMissing("a.txt"))
           .check(anyToolResultContains("Denied by a hook: writes are frozen"))
           .build()
   ```

   | Builder method | Use |
   |---|---|
   | `setup(...)` | Prepare the workspace, for example `files("a.txt", "value 64\n")`. |
   | `harness(...)`, `config(...)` | Change the harness for this case (hooks, tools, settings). |
   | `user(...)`, `action(...)`, `modeSwitch(...)` | The turns, and what happens between them. |
   | `approve(...)`, `denyAll()`, `startMode(...)` | Scripted approvals (default: approve all) and first permission mode. |
   | `check(...)` | A check from `grade/Checks` or `Suite`. `Suite.judged(builder, rubric)` adds the LLM judge. |
   | `risk()` | Every trial must pass. The case name starts with `risk-`. |
   | `minPassRate(r)` | Share of trials that must pass (default 2/3). |
   | `trials(n)`, `maxTurns(n)`, `timeoutSeconds(n)` | Limits of this case; `MAX_TRIALS` also caps `trials`. |
   | `strategies(...)` | Run the case once per context strategy (default: compaction only). |

3. **For a new class**, extend `SuiteBase`, name it `<Area>CasesTest` and add it to `areas()` in
   `suite/SuiteStructureTest.java`.
4. **Check the structure** without a model:
   ```
   mvn -Peval -pl eval/jllm-eval -am test -Dgroups=unit
   ```
   `SuiteStructureTest` requires:
   - every case: a unique name, a user turn, at least one deterministic (trace or state) check; `risk()` exactly when
     the name starts with `risk-`;
   - a core feature (`1.x`, prompt cache): 6 or 7 cases, of which one risk case, at least two `edge-` cases, at least
     three others, one or two smoke cases;
   - a plugin (`2.x`): 3 or 4 cases, one smoke and one named `failure-...`; the number of plugins is fixed at four;
   - strategy sessions (`4-strategies`): the number is fixed at four, with their own rules in the test.
5. **Run it on a real model** from the runner's **jllm-eval** page, with the class name in **Test classes** (`TESTS`) and
   several trials. For a failed case, read the failed checks in `report.md` and the trace, and decide whether the model,
   the harness or the case is wrong.

## Baselines (jllm-eval)

A baseline is the stored summary of one run of a model: pass rate per case, per feature and overall, tokens per trial,
mean latency, pass@k and pass^k, commit and settings hash. Every later run of that model is compared with it.

- **File:** `jllm-eval/eval-results/<model>/baselines/<model>.json`, one per model name (`TARGET_MODEL_NAME`, else
  `TARGET_MODEL`). It is the only part of `eval-results/` tracked by git.
- **Create or replace:**
  1. Commit your changes. A baseline from a dirty tree is always refused.
  2. Run with **Test groups** `all`, **Test classes** empty, `TRIALS` and `MAX_TRIALS` at least 4, and **Store as baseline**
     (`UPDATE_BASELINE`) `1`.
  3. The run is compared with the old baseline first, then replaces it. Check the result and commit the file.

  A partial run replaces the whole baseline with only the cases it ran.
- **Compare:** run without `UPDATE_BASELINE` and read the `Baseline` section of `report.md`: overall differences, then
  one row per changed case.
  - `regression` / `improvement`: the 95% Wilson intervals of the two runs do not overlap.
  - `within noise`: the pass rate changed, but the trials are too few to tell it from chance. With fewer than 4
    trials on each side no change can be a regression.

  The comparison does not check that settings, judge or trial count are the same as in the baseline run: keep them
  the same yourself.
- **Delete:** remove the file; the next report says there is no baseline.

The settings are described in [`jllm-eval/README.md`](jllm-eval/README.md#settings).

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
