# Plan: `eval/jllm-harness-bench` (Qihoo360/harness-bench)

NO RETROCOMPATIBILITY. Status 2026-12-16: runner in `eval/jllm-harness-bench/` complete for this plan (trials, batches with total file, terminal questions and estimate, usage-limit stop exit 75, resume with parameter checks, `--score-workers`); fake smoke **blocked**: the x86_64 remote daemon `192.168.1.96:2375` timed out and the local Docker is aarch64. Layout rules: [evalfolder](evalfolder.md); sibling runners: [harborswe](harborswe.md).

## What the benchmark is

300 offline workflow tasks (274 general `standard274`, 26 multimodal), six families (software engineering, business
operations, ...). Per task: instruction, seed workspace, environment, hidden evaluators. Graders read only the final
workspace/artifacts; score = weighted modules (a module counts only if all its checks pass) times safety gates.
Each harness runs in its own Docker image selected by `--harness`; grading runs in an offline grader container.
Trial output: `transactions.jsonl`, `trajectory.jsonl`, `session-summary.json`, `result.json`.

## Harness contract (from `docker/README.md`)

One entrypoint, one agent turn, exit code forwarded. Mounts: `/workspace` (rw), `/runtime` (rw), `/state` (rw, fresh
harness home), `/run/harness` (ro: rendered prompt + config), `/trace` (rw: events, stdout, stderr). Env:
`HARNESSBENCH_PROMPT`, `HARNESSBENCH_CONFIG` (paths). The wrapper must not install packages or reach another model
endpoint at runtime; the model endpoint is a no-secret one over a Docker bridge network (variable name not documented).
Existing harness images: `docker/harnesses/{claude-code,codex,goose,hermes,nanobot,opencode}`, OpenClaw separate.

## Approach

Add `jllm` as one more harness in the upstream runner, driven from our own module, upstream untouched:

1. `eval/jllm-harness-bench/` (Python, `uv`, pinned upstream commit as dependency or git checkout under
   `.downloaded-libs`; same shape as `jllm-swe`: `pyproject.toml`, package, `scripts/*.sh|.ps1`, `envs/` presets without
   keys, `tests/` with no network/Docker/LLM).
2. Harness image `jllm`: JRE + shaded `jllm-cli` jar, entrypoint runs
   `jllm-cli --mode auto --sandbox none --workdir /workspace --settings <fixed profile> --prompt "$(cat $HARNESSBENCH_PROMPT)" --max-turns N --timeout T --json-result /trace/jllm-result.json`
   with an empty jllm home (`-Djllm.home`) under `/state`. The container is the sandbox.
3. Fixed settings profile like `jllm-swe/settings.json` (no web/MCP/REST/sub-agents unless a task needs them; decide per
   task family, see open questions). Hash of settings, jar, JRE, system prompt recorded in run info.
4. Map `/trace` output: the jllm result file becomes `session-summary.json`; also emit a `trajectory.jsonl` if the
   upstream grader or reports need it.
5. Reporting through `eval/common` (`result.py`, `budget.py`, `report.py`, `runinfo.py`): summary in
   `eval/results/harness-bench/<run>/`, row in `eval/index.md`, raw output git-ignored. Cost caps opt-in only, capped
   run never a benchmark result.
6. Fake mode (no model): a stub provider answering scripted tool calls, to prove plumbing end to end, scored, marked
   `fake`, kept out of the index.

## Steps

1. Read upstream: `docker/README.md`, `tools/harness_runtime.py`, `tools/run_benchmark.py`, `docs/PROVIDER_TRACE.md`,
   `docs/TASK_AUTHORING_AND_ACCEPTANCE.md`, `docs/CPU_DOCKER_GPU_VLLM_RUNBOOK.md`, `docs/EVALUATION_AND_SCORING.md`;
   record harness registry location, model-endpoint protocol (OpenAI vs Anthropic), how the budget proxy and
   provider trace work. Also check the per-task time, memory and CPU limits against the JVM (startup, JRE in the
   image, heap such as `-Xmx1g`); confirm in the first smoke runs. Also check whether any SWE task needs web access:
   the tasks are offline, so web tools stay off unless one does.
2. Decide integration: (a) patch/extend upstream registry from a fork, or (b) own runner reusing their task packages and
   grader image. Prefer (b) if the registry is closed.
3. Provider access: jllm needs an endpoint it speaks. If upstream forces OpenAI-compatible only, use LiteLLM (already
   integrated) as the bridge; keep keys out of images and results.
4. Build image, smoke 1 task with fake mode, then 3-5 real tasks, then a sampled subset, then the 274. Never next to a
   `jllm-eval` or SWE run.
5. Compare with a reference harness from upstream (e.g. opencode or claude-code) on the same model and tasks; report
   pass rate, score, cost per task, with the task-count error bars as in `eval/index.md` notes.
6. Docs: row in `eval/README.md` parts table, tasks in `harborswe.md`, notes in `eval/index.md`.

## Decisions (2026-12-15)

- Scope: **software-engineering family only** of the 274 general tasks. The 26 multimodal tasks are out (no Playwright,
  no vision model). Size: Software Engineering is **88 of the 274 general tasks** (`catalog/task_catalog.csv`, domain column; upstream commit `b8d8963`, pinned in `eval/jllm-harness-bench/UPSTREAM`). Other families stay out until the SWE family is scored; the task filter is part of the run spec and
  recorded in the run info.
- Web fetch/search tools **may be on, only where a task needs them**: per-task switch in the settings profile (off by
  default, on for tasks that require it), recorded per task. A run with web on is marked not isolated, as in `jllm-swe`.
- Docker: daemon chosen as usual by `eval/common` `jllm_eval_common.dockerhost` (reuse, nothing new): `DOCKER_HOST`
  when set, then the local docker (Windows named pipe, `tcp://localhost:2375`), then the Linux/macOS socket files. The
  run scripts export the choice as `DOCKER_HOST`. For this test it is the remote daemon from `DOCKER_HOST`, **no WSL**.
  Runs go from PowerShell (`.ps1` scripts first-class).
- **Security is not a goal of this test**: open network (default bridge), no `--internal` network, no egress proxy, no
  daemon hardening. Web tools therefore need no special handling. The run info still records `isolated: false` so the
  result is never presented as an isolated run. Keys still stay out of images and committed results (cheap, kept).

## Model budget (same as `jllm-swe` and `jllm-eval`)

Reuse `eval/common/budget.py` (`Limits`, `RunBudget`), no new mechanism; `jllm-cli` stays unchanged.

- **Turns and time:** already in the harness, nothing to build. `HarnessConfig.maxTurns` (jllm-cli `--max-turns`, default
  40, model calls per user turn; `jllm-swe` passes 50, `jllm-eval` cases default to 40) and the CLI `--timeout` (default
  1800 s per task in `jllm-swe`). Pass both explicitly and record them in the run info. Turn extension
  (`HarnessConfig.TurnExtension`, `RunLimits`) stays off in the benchmark profile so the cap is fixed.
- **Cost caps opt-in only:** `--max-task-cost` and `--max-run-cost`. A task over its cap is scored failed after the fact,
  a run over its cap starts no more tasks. A run with a cap is marked **capped** and is never a benchmark result.
  No cap by default.
- **Prices:** the CLI has no price option, so a cost of 0 with tokens used is computed in the runner from `PRICE_INPUT`,
  `PRICE_OUTPUT`, `PRICE_CACHE_READ`, `PRICE_CACHE_WRITE` (USD per million tokens, environment). Cost and tokens per task
  come from `--json-result`.
- **Size set before the run:** tasks x trials is chosen up front. On a terminal the runner asks how many tasks (default
  3, at most 20 without `--yes`), trials and workers, prints the plan with a cost **estimate**, and asks `Continue? [y/N]`
  (default No). Without a terminal, in CI or with `--yes`, `--limit` or `--id` is required: a run never takes all tasks
  by default.
- **Usage limit or quota** (a 429 with quota/credit/billing words, not a plain per-minute limit): stop without retrying,
  leave the remaining tasks unfinished, print the resume command, exit 75. `--resume RUN_ID` runs only unfinished tasks
  with the original parameters.
- **Rate limit (from `jllm-eval`):** a per-host requests-per-minute pacer in front of the model endpoint, shared by all
  workers, so parallel tasks stay under the provider's RPM. In the Python runner this means either a pacing LiteLLM proxy
  between harness and provider (preferred, one place for all containers) or a small shared limiter; decide in step 3.
- **Model:** no default, ever. `--provider` and `--model` are required (a run without them fails with a usage error), set
  through the same `scripts/envs/` preset style and options as the other runners; the reference harness is given the
  same model explicitly. Budget and API credit are not a concern for this test: no caps, no account check.
  Nothing large starts by default (the run-size question stays).
- Never run next to a `jllm-eval` or `jllm-swe` run (shared rate limits).

## Parallelism and batching (same options as `jllm-swe`)

- `--workers N`: N task containers in parallel (default 2; on a terminal it is asked, with the proposal
  `min(CPUs/2, memory GB/4)` read from `docker info`). Each container gets a memory and CPU limit (`--memory`, `--cpus`,
  `--xmx`, recorded). Never next to a `jllm-eval` or `jllm-swe` run.
- No model-slot option: with a local server, set `--workers` and the server's parallel slots yourself, and keep jllm's
  `--context-tokens` within the per-slot context. MoE models gain total throughput from 2-4 workers; a dense model on
  one GPU gains little.
- `--score-workers N`: size of the upstream grader (default `min(2, proposal)`); grading runs in the offline grader
  container, after the batch, never inside the agent container.
- `--batch-size N` (default 5, `0` = one single run): each batch is its own run (`<timestamp>-bNN`), scored and pruned
  before the next starts, so the Docker host holds one batch of images and workspaces; a total file
  (`<stamp>-total.md`) is written at the end; a failed batch is retried once and then listed with its resume command.
  `--limit`, `--id`, `--fake` and `--resume` run as one single run, as in `jllm-swe`.
- `--trials N`: one result per trial, scored separately; summary has mean score, pass@k and pass^k (reuse
  `eval/common/report.py`).
- `--resume RUN_ID`: runs only unfinished tasks and trials with the original parameters (a change is refused); exit codes
  as in `jllm-swe` (0 ok, 1 failed, 2 bad options, 3 unfinished, 75 usage limit, 130 interrupted).
- Same per-run questions on a terminal (tasks, trials, workers, estimate, `Continue? [y/N]`).

## Docker host check (PowerShell, 2026-12-15)

`DOCKER_HOST=tcp://192.168.1.96:2375`; daemon 20.10.24 linux/amd64, 8 CPUs, about 107 GiB RAM, root `/var/lib/docker`.
`docker run --rm alpine:3 echo ...` returned its output (so the empty-output `wslrelay` problem in
[harborswe](harborswe.md) does not apply to this host). Only `bridge`-type networks exist, which is what the runs use.
Disk free on the host not checked yet.

Risks that follow from a remote daemon:

- **Bind mounts resolve on the daemon host, not on the Windows machine.** Upstream mounts `/workspace`, `/runtime`,
  `/state`, `/run/harness`, `/trace` from host paths, so its runner cannot work from Windows against this daemon as is.
  Options: (a) our own runner copies files in/out with `put_archive`/`get_archive` as `jllm-swe` does (preferred, also
  fits step 2 option b); (b) run upstream's runner on the Docker host itself (needs shell access there); (c) named
  volumes filled via a helper container. Decide in step 1-2.
- Upstream's runner is Python with `docker` calls and likely Linux-oriented; check it runs on Windows at all.
- Daemon 20.10 is old: check upstream image features (BuildKit, `--mount`, compose version) against it.

## Findings of steps 1-3 (2026-12-15, upstream `b8d8963`)

**Decision: own runner (option b)**, `put_archive`/`get_archive` as in `jllm-swe`, upstream untouched. Reasons: upstream's
controller binds host paths (`--mount type=bind`) that resolve on the daemon host, calls `os.getuid()` (no Windows), and
reaches its model proxy through `host.docker.internal`. Fallback if ever needed: run upstream's controller on the Docker host
(needs shell access there) with `SPECS["jllm"]` registered and `render_harness_config` patched from a wrapper, `--harness-image`
skipping the build.

- **Trial (agent):** image entrypoint `/opt/harness/bin/run`, user 1000:1000, read-only rootfs, `/tmp` tmpfs **noexec** (JVM:
  `-Djava.io.tmpdir=/state/tmp`), 4 GB, 2 CPUs, pids 512, bridge network. Env: `HARNESSBENCH_{PROMPT,CONFIG,WORKSPACE,STATE,TRACE}`,
  `GIT_CONFIG_GLOBAL=/state/gitconfig`. Prompt = `instruction.md` with `$WORKSPACE`->`/workspace` and an appended "Enforced
  workspace change contract" (from `mutation_contract`); `workspace/` seed copied to `/workspace`. Timeout `timeout_sec` per task
  (1800-7200 s; no in-container timeout upstream, we use jllm `--timeout`). Exit 124 = timeout; error strings like "stream stalled"
  in output are fatal upstream: avoid them. At least one file in `/trace`.
- **Model endpoint:** upstream proxy forwards to any base URL and injects the key; Anthropic direct is possible
  (`--base-url https://api.anthropic.com`), `--thinking off` needed (else it injects adaptive thinking, Haiku may reject).
  jllm speaks Anthropic Messages natively (`--provider anthropic`), so no bridge; the key goes in per exec, as in `jllm-swe`.
  Our runner has no proxy, so cost and turns come from `--json-result` (as in `jllm-swe`).
- **Grading standalone is feasible:** build `docker/grader/Dockerfile` (context = upstream repo; git must be 2.39.5), then
  `docker run --network none --read-only --user 1000:1000 --memory 512m --cpus 1 --pids-limit 128`, workspace `:ro` at `/workspace`,
  runtime `:ro` at `/runtime`, task dir `:ro` at `/hidden`, env `HARNESSBENCH_TASK_ID`, `_REQUIRED_ARTIFACTS` (JSON list from
  task.yaml), `_OUTCOME_TEST`, `_CASES_JSON` (cases.yaml as JSON), `_MUTATION_REPORT`. Remote daemon: fill a volume or a
  helper container via `put_archive` instead of binds. Stdout is one JSON object: `outcome_score`, `task_success`
  (score >= 0.8, no failed gate or core case), `checks[]`, `failed_gates`. Workspace must be a plain tree (no symlinks or special
  files); the mutation report (before/after manifests) is needed for the protected-path gates, else skipped (record that).
- **SWE set (88):** 83 need only Python 3.12 stdlib, git, sqlite3 (264 also node 22). Agent image needs: python 3.12, git 2.39+,
  sqlite3, node 22, pytest 8.3.5, ripgrep, plus the JRE and jar. **Not runnable by a custom harness:** 262-265 (trusted tool
  service + docker verdicts via hooks), 273 (Dockerfile overlay, unclear); 003 and 241 need the git repo/remote built by their
  hooks into `/runtime` (re-implement or exclude). Default selection excludes these 7 plus the 10 semantic-judge SWE tasks -> **71 runnable tasks** (`--list`).
- **Semantic judge tasks** (e.g. 001, 004, 006; `semantic_judge` in task.yaml) call `/v1/chat/completions` with a fixed dummy
  key: not usable with Anthropic. Exclude (grep the SWE set for `semantic_judge`) or grade with the judge off and mark it.
- **No task needs web access** (instructions say offline); web tools stay off, so the per-task web switch is unused for now.
- **Rules to keep:** timeouts and model errors are graded from the final workspace, never dropped; only real infrastructure failure
  (auth failure, container setup, missing trace) is rerun and quarantined. Report completed-only means never.
- **Haiku 5.5:** `--provider anthropic --model claude-haiku-5-5`, key `ANTHROPIC_API_KEY`, `--net open`.

## Next steps (build)

1. `catalog.py`: exclusion list (003, 241, 262-265, 273, semantic-judge tasks), manifest of task.yaml fields.
2. `image.py`: build agent image (python 3.12 + git + sqlite3 + node 22 + pytest + JRE + jar) and the grader image on the remote daemon.
3. `trial.py`: container via `put_archive`, run jllm, read `/workspace` back, then grader via copy-in; parse result.
4. `runner.py`, `cli.py`: workers, resume, budget, fake mode, report (copy patterns from `jllm-swe`, move shared container code into `eval/common`).
5. Smoke with fake, then 3 real tasks on Haiku 5.5.

## Build status (2026-12-16)

Done: `plan.py` (terminal questions, estimate, confirm), `cli.py` (run spec in `run.json`, `--trials`, `--all` batches
`<stamp>-bNN` with `<stamp>-total.md`, one retry per failed batch, exit 75 on usage limit, `--resume` refuses changed
parameters, `--score-workers`), `trial.py` (`is_usage_limit`, grading semaphore). 30 unit tests pass (`tests/`).

Deviations from the plan, on purpose:

- **No RPM pacer.** The model calls happen inside the containers, so a host-side limiter cannot see them; a pacing proxy
  was not built. Use fewer workers for a rate-limited key.
- **Grading stays inline** after each agent trial (its own grader container, from the start), with a semaphore for
  `--score-workers`; not a separate phase after the batch. Batch pruning removes nothing extra: the agent containers and
  grader volumes are already removed per trial, and the two images are shared.
- **Batches only with `--all`.** `--limit`, `--id`, `--fake` and `--resume` run as one run, as the plan says.
- **Index row for a batched run only when every batch is done** (a partial one has no total yet; its batch summaries
  keep the status).

Blocked: **fake smoke and the first real Haiku runs on this Mac.** `DOCKER_HOST=tcp://192.168.1.96:2375` timed out, and the
local daemon is aarch64 (the runner requires x86_64). `ANTHROPIC_API_KEY` is not set in this session. Run:
`cd eval/jllm-harness-bench; uv run python -m jllm_harness_bench.cli --fake --limit 1` on the x86_64 daemon first.

## Open questions

