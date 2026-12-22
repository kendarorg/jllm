# jllm-harness-bench

Runner for [Qihoo360/harness-bench](https://github.com/Qihoo360/harness-bench) (pin in `UPSTREAM`) with the unchanged
jllm harness as one more harness image. Scope: the 274 general tasks, by level (`multimodal-tasks/` is not in the
catalog). Other agents for the same tasks: `--agent opencode`, `--agent mini`. On the page, **What to run** has
one checkbox per agent plus `reference` and `fake`; each checked box is one run over the same tasks.

**Status:** trials, batches (planned by the eval runner) with a total file, usage-limit stop (exit 75), resume, the model
proxy, the reference mode and the task-by-task comparison are implemented and unit tested. They have not yet been
validated on a Docker daemon or against a real model; runs recorded before them (see `eval/index.md`) used other
settings (50 turns, each harness's own defaults and token counts). The runner is Java
(`org.kendar.llm.evalrunner.harness` in [jllm-eval-runner](../../wizards/jllm-eval-runner/README.md)); this folder holds the pin,
the benchmark profile (`settings.json`) and `docker/` (the harness image files of upstream's OCI contract).

Runs are started from the **harness-bench** page of [jllm-eval-runner](../../wizards/jllm-eval-runner/README.md): a form of the
options below. The eval runner lists the selected tasks from the upstream catalog, plans the batches, shows the cost
estimate and runs each batch as the step `jllm-harness-bench --run-id <stamp>-bNN --id ... <options>` in the job's
process; its **Resume run** list resumes a whole batched run (`<stamp>`) or one run (`--resume`).

- **Levels:** `--level L` (repeatable; `base` when absent). Every catalog task is in one level or left out:

  | Level | Tasks | What |
  |---|---|---|
  | `base` | 71 | Software Engineering, no hook, no own Dockerfile |
  | `lev1` | 95 | every other domain, same kind of task |
  | `lev2` | 27 | a hook (`hooks_module`), an own `environment/Dockerfile`, or both: not runnable yet |
  | left out | 79 | a semantic judge |
  | left out | 2 | images, video or sound in the seed workspace or the required artifacts (051 png, 272 mp4) |

  The tasks of the requested levels run together as one list sorted by id, with one summary. Each task row records its
  level; the summary has a Levels line, a Level column and, with more than one level, the pass rate and statistics of
  each level. `--id` accepts only tasks of the requested levels; `--limit` takes the first N of the joined list. A resume
  keeps the run's levels (runs from before the levels are `base`). Pass rates compare only between runs of the same levels.
- **Size:** `--limit N` or `--id ID` (repeatable), one of them required. No questions: the eval runner page is the UI
  (size, all tasks, batch size, the cost estimate from earlier final runs of the same model).
- **Trials:** `--trials N` (fake runs: 1). Summary has mean, pass@k and pass^k.
- **Fake:** `--fake`, no model: canned reply, scored (an untouched workspace scores 0); proves the plumbing.
- **Reference:** `--reference`, no model and no agent: the task's seed with its `tests/reference` laid over it (without
  `setup_reference.py`) is graded as the final workspace. Every task is expected to pass; a failure points to the runner.
- **Compare:** Reports page, action `compare`: check two or more harness-bench runs; the result
  (`eval/results/harness-bench/_compare/`) separates the tasks that fail in every run from those that fail in some. Only
  tasks present in every run are compared; runs of different levels are marked as not comparable by pass rate.
- **Settings, the same for every agent:** `--max-turns` (150 model calls), `--max-output` (32768 tokens per call),
  `--context` (200000), `--temperature` (1.0), `--thinking` (high; Qwen and Gemma: the chat template switch),
  `--max-model-len` (default: the context). `--model-version`, `--reasoning-parser`, `--server-thinking on|off` describe
  the server and are recorded with the run. A Qwen server needs the Qwen reasoning parser and thinking on.
- **Model proxy:** each trial starts a proxy inside the agent container and points the agent at it. It refuses calls
  over the turn limit, sets temperature and thinking, clamps the output tokens and counts calls and tokens
  (`proxy-calls.jsonl`, `proxy-summary.json` in the trial folder; no credentials). Thinking tokens are the provider's
  count, else counted with the server's `/tokenize`, else estimated from the text; they are part of output. The provider
  needs a default endpoint (anthropic, openai, grok, qwen) or `--base-url`.
- **Batches** (eval runner): **Batch size** tasks per batch with all their trials (default 5; `0` or a fake model = one
  run). Batch `k` is the run `<stamp>-bNN`; the plan is `<stamp>/run.json` (`spec`, `batches` with `run` and `units`). A
  failed batch is resumed once, exit 75 stops; `<stamp>-total.md` and the index row are written when every batch is done.
  A resume of `<stamp>` runs only the batches without a finished report.
- **Results:** each run folder's `run.json` holds the spec, the units, the rows and a `report` object (raw run data,
  rewritten after every trial); the eval runner renders `summary.md`, the totals and the indexes from it. Per trial:
  `tasks/<id>/trial-N/` with `cli-output.txt`, `jllm-result.json` (opencode: `opencode-events.jsonl`, mini:
  `mini-traj.json`), `workspace.tar`, `grade.json`. Each row keeps the proxy's figures (tokens, thinking, `calls`,
  `calls_with_usage`) and, in `harness_usage`, the harness's own (input, output, thinking, cache read, cache write) as
  the harness reports them: whether a harness's output includes its thinking differs between harnesses.
- **Agents:** `--agent jllm|opencode|mini`, `--agent-version` (opencode: `latest/download` or `download/vX.Y.Z`; mini:
  `latest` or a mini-swe-agent version). The agent run is shared with [jllm-swe](../jllm-swe/README.md)
  (`org.kendar.llm.evalrunner.agent.AgentRun`): user 1000, the proxy, the settings. mini comes as a bundle (a
  self-contained Python with mini-swe-agent, built once into `eval/results/_cache/`, extracted into `/mini`).
- **Network:** `--net closed` (default: an internal Docker network, `--network`, where only the model endpoint is
  reachable) or `--net open` (`bridge` or `--network`; the run is not isolated). Fake and reference runs have no network.
- **Keys:** the provider's key variable, and `--key-env NAME` (repeatable) for more variables handed to the agent.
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
- **Images:** `jllm-hb-agent:2` (Python with upstream's task toolchain, git, node, ripgrep; the jar and the JRE are copied into each container),
  `jllm-hb-grader:<commit>` (upstream's `docker/grader/Dockerfile` unchanged),
  built once with `docker build` from a context on stdin.
- **Grading:** the final workspace and the agent's `/runtime` go to named volumes; upstream's grader runs read-only, without network or
  capabilities. The mutation report (protected paths, undeclared changes) is upstream's `oracle_contract`, run in the
  grader image on the manifests of the seed and the final workspace.

`.jllm/` (the harness history in the project dir) is dropped from the final workspace before grading, as in `jllm-swe`.
Upstream is cloned with git to `.downloaded-libs/harness-bench` (git-ignored, never modified) when missing; the JRE and
the opencode release are cached in `eval/results/_cache`.
