# jllm-harness-bench

Runner for [Qihoo360/harness-bench](https://github.com/Qihoo360/harness-bench) (pin in `UPSTREAM`) with the unchanged
jllm harness as one more harness image. Scope: the **Software Engineering** domain (88 of the 274 general tasks, 71 of them
runnable here). Other agents for the same tasks: `--agent opencode`, `--agent mini`.

**Status:** the runner covers trials, batches (planned by the eval runner) with a total file, usage-limit stop
(exit 75) and resume. Real Haiku runs exist from 2026-12-15 (see `eval/index.md`). The runner is Java
(`org.kendar.llm.evalrunner.harness` in [jllm-eval-runner](../jllm-eval-runner/README.md)); this folder holds the pin,
the benchmark profile (`settings.json`) and `docker/` (the harness image files of upstream's OCI contract).

Runs are started from the **harness-bench** page of [jllm-eval-runner](../jllm-eval-runner/README.md): a form of the
options below. The eval runner lists the selected tasks from the upstream catalog, plans the batches, shows the cost
estimate and runs each batch as the step `jllm-harness-bench --run-id <stamp>-bNN --id ... <options>` in the job's
process; its **Resume run** list resumes a whole batched run (`<stamp>`) or one run (`--resume`).

- **Size:** `--limit N` or `--id ID` (repeatable), one of them required. No questions: the eval runner page is the UI
  (size, all tasks, batch size, the cost estimate from earlier final runs of the same model).
- **Trials:** `--trials N` (fake runs: 1). Summary has mean, pass@k and pass^k.
- **Fake:** `--fake`, no model: canned reply, scored (an untouched workspace scores 0); proves the plumbing.
- **Batches** (eval runner): **Batch size** tasks per batch with all their trials (default 5; `0` or a fake model = one
  run). Batch `k` is the run `<stamp>-bNN`; the plan is `<stamp>/run.json` (`spec`, `batches` with `run` and `units`). A
  failed batch is resumed once, exit 75 stops; `<stamp>-total.md` and the index row are written when every batch is done.
  A resume of `<stamp>` runs only the batches without a finished report.
- **Results:** each run folder's `run.json` holds the spec, the units, the rows and a `report` object (raw run data,
  rewritten after every trial); the eval runner renders `summary.md`, the totals and the indexes from it. Per trial:
  `tasks/<id>/trial-N/` with `cli-output.txt`, `jllm-result.json` (opencode: `opencode-events.jsonl`, mini:
  `mini-traj.json`), `workspace.tar`, `grade.json`.
- **Workers:** `--workers N` task containers (default 2).
  `--score-workers N` caps the grader containers running at once.
- **Caps:** `--max-task-cost`, `--max-run-cost`, opt-in. A capped run is marked and is never a benchmark result.
- **Usage limit:** a provider quota/usage refusal (not a per-minute rate limit) stops the run with exit 75, the refused
  trial unrecorded; `--resume` runs it again.
- **Exit codes:** 0 ok, 1 a task not scored, 2 bad options, 3 unfinished, 75 usage limit, 130 interrupted.
- **Resume:** the run's parameters are stored in `run.json`; a resume refuses any explicitly different option.
- **Prices:** `PRICE_INPUT`, `PRICE_OUTPUT`, `PRICE_CACHE_READ`, `PRICE_CACHE_WRITE` (USD per million tokens) give the cost.
- **Daemon:** the `DOCKER_HOST` the eval runner selects, through the docker CLI; it must be x86_64 (the benchmark images are).
  Not implemented: a requests-per-minute pacer in front of the model endpoint (use fewer workers for a rate-limited key).
- **Images:** `jllm-hb-agent:1` (Python, git, node, ripgrep, pytest; the jar and the JRE are copied into each container),
  `jllm-hb-mini:1` (plus mini-SWE-agent), `jllm-hb-grader:<commit>` (upstream's `docker/grader/Dockerfile` unchanged),
  built once with `docker build` from a context on stdin.
- **Grading:** the final workspace goes to named volumes; upstream's grader runs read-only, without network or
  capabilities. The mutation report (protected paths, undeclared changes) is upstream's `oracle_contract`, run in the
  grader image on the manifests of the seed and the final workspace.

`.jllm/` (the harness history in the project dir) is dropped from the final workspace before grading, as in `jllm-swe`.
Upstream is cloned with git to `.downloaded-libs/harness-bench` (git-ignored, never modified) when missing; the JRE and
the opencode release are cached in `eval/results/_cache`.
