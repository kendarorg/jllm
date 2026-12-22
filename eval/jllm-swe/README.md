# jllm-swe

SWE-bench runner for the unchanged jllm harness. Per instance and trial: a container of the official instance image
(repo at `base_commit` in `/testbed`, environment installed), the jllm-cli jar, the issue text (`/jllm/prompt.txt`) and
a Linux JRE copied in under `/jllm`, `jllm-cli --mode auto --sandbox none --workdir /testbed --settings
/jllm/settings.json --prompt "$(cat /jllm/prompt.txt)"`, then `git diff` as the patch. Output:
`eval/results/swe/<run>/` with `run.json` (its `report` object holds the raw run data), `trial-N/predictions.jsonl`
(official format) and `trial-N/instances/<id>/`; the eval runner renders `summary.md`, the totals and the indexes from
`run.json`.

The runner is Java, part of [jllm-eval-runner](../../wizards/jllm-eval-runner/README.md) (package
`org.kendar.llm.evalrunner.swe`, the `jllm-swe` and `opencode-swe` steps of the page **SWE-bench**, agents jllm and
opencode; Docker through the docker CLI, package `org.kendar.llm.evalrunner.docker`). This folder keeps
what is not Java: `settings.json` (the benchmark profile), `prompts/`, and the Python project of the **official
harness** (`uv run --project eval/jllm-swe python -m swebench.harness.run_evaluation`, called by the runner to score;
`winshim/` makes it import on Windows). mini-SWE-agent runs with `uv tool run`. `uv run pytest` checks the shim.

The step options (the page builds them): `--fake [gold|noop|edits]`, `--limit N` or `--id ID...` (required), `--resume
RUN_ID`, `--provider`, `--model`, `--base-url`, `--thinking`, `--key-env`, `--trials`, `--workers`, `--score-workers`,
`--net`, `--network`, `--memory`, `--cpus`, `--xmx`, `--max-turns`, `--timeout`, `--max-task-cost`, `--max-run-cost`,
`--system-prompt-file`, `--no-prune-images`, `--instances FILE` (a JSONL of instances instead of the dataset; not
scored unless `--score`), `--backend host --source PATH` (fake runs on a local fixture), `--no-score`. Instances come
from the Hugging Face datasets-server API (rows cached in `eval/results/_cache/dataset-rows/`).

The step asks nothing: `--limit` or `--id` is required (fake runs have one trial). The eval runner page is the UI: size (with an **All instances** box), batches and a cost estimate from earlier final runs of the same model.

### Agent jllm

Built for small machines: the instances run in batches (**Batch size**, default the workers, 5 without workers; `0` =
one single run). Each batch is its own run (`<timestamp>-bNN`, the instance ids passed as `--id`), scored and pruned
before the next starts, so the Docker disk holds only one batch of instance images. **First N instances** takes the first
N sorted by id. A batch that fails is resumed once (`--resume <timestamp>-bNN`); exit 75 (usage limit) stops the job.
At the end the eval runner writes `eval/results/swe/<timestamp>-total.md`. A fake model, instance ids or a
resume run as one single run; the **Resume run** list resumes a batch with only `--resume` (the run keeps its own
parameters).

### Agents mini-SWE-agent and opencode

Reference runs on the same instances with the same limits and the same scorer (the official harness, called by the eval runner), in batches
(default: the workers): per batch the agent, scoring and image pruning, each step retried once; exit 75 stops the job;
`total.md` at the end (written by the eval runner). Output: `eval/results/mini/<stamp>/batch-NN/` and
`eval/results/opencode/<stamp>/batch-NN/`. Resuming a run folder skips the batches that have a `summary.md`; keep the
other options as in the original run.

- **mini-SWE-agent** (bash-only, public): `uv tool run --from mini-swe-agent mini-extra swebench`, model as a litellm
  name (default `anthropic/claude-haiku-5-5`, key `ANTHROPIC_API_KEY`), container 2 GB / 2 CPUs, 50 steps, no cost
  cap; mini-SWE-agent keeps its own 60 s per-command timeout (jllm: 1800 s per task).
- **opencode** (public coding agent): the `opencode-swe` step (Java), in the instance containers like jllm (binary cached on
  the runner side and copied in, SHA-256 recorded in `run.json`), against any OpenAI-compatible endpoint (**Model**,
  **Base URL**; key, if needed, in `OPENCODE_ENDPOINT_KEY`), with file/shell tools allowed and web and sub-agents denied.
  The container network defaults to `bridge` (open): the endpoint is on the LAN and opencode fetches its provider
  package on first use. **Max turns** (default 150, as jllm and mini-SWE-agent) is opencode's step limit
  (`agent.build.steps`); timeout 7200 s per task. Scored like mini-SWE-agent.

## Full run on a remote Docker host

All 50 instances of the default dataset, jllm first, then the mini-SWE-agent reference, one after the other (the runner
runs one job at a time, never next to a `jllm-eval` run). Tested on a remote daemon with 6 CPUs and 16 GB: 3 workers
made the daemon stop answering (setup timeouts, a stuck container); **2 workers** ran without hangs.

1. Environment page: `DOCKER_HOST` (e.g. `tcp://192.168.1.45:2375`), `ANTHROPIC_API_KEY`, and `PRICE_INPUT` `0.10`,
   `PRICE_OUTPUT` `0.50`, `PRICE_CACHE_READ` `0.01`, `PRICE_CACHE_WRITE` `0.125` (USD per 1M tokens, for the cost
   figures). The Checks page shows the daemon and the suggested workers.
2. SWE-bench, agent jllm: provider `anthropic`, model `claude-haiku-5-5`, network `open`, workers 2, score workers 1, trials 1,
   first N instances 50, batch size 5.
3. SWE-bench, agent mini-SWE-agent: model `anthropic/claude-haiku-5-5`, workers 2, score workers 1, first N instances 50,
   batch size 5, max turns 150, memory `2g`, CPUs 2.
4. The runner records each run in `eval/data` when its last batch is final (else: Reports page, action record);
   `eval/index.md` and `eval/data/swe-bench/` list it.

- Sizing: `min(CPUs / 2, memory GB / 4)` workers (each jllm container 4 GB / 2 CPUs, mini 2 GB / 2 CPUs).
- A batch that still fails after its retry is listed in the job log; resume it from the page. The totals
  (`<stamp>-total.md`, mini: `total.md`) are written at the end.
- Scoring lists every container on the daemon. A stuck `jllm-swe-*` container makes it time out; the error line names the
  cause and the traceback goes to `trial-N/harness-error.log`. Remove the container
  (`docker rm -f <name>`), then `--resume <run-id>`.

## Safety and fixed profile

- The agent never runs on the host. A run with a real model needs the container backend and `--network NAME`, a Docker
  network created with `--internal` where only the model endpoint is reachable (for instance a LiteLLM proxy attached
  to it and to the outside; use `--base-url http://litellm:4000`). The runner refuses a network that is not internal.
  Fake runs use `network_mode=none`. The summary records `network: model-endpoint-only` or `none`.
- No bind mounts (the daemon may be remote, `DOCKER_HOST=tcp://...`): files go in with `docker cp - NAME:/` (a tar), out with
  `docker cp NAME:PATH -`. Exec output and exit status are read through files, so a daemon behind `wslrelay` (empty output, exit
  0) cannot hide a failure. The container has 4 GB (JVM `-Xmx1g`), 2 CPUs; `--memory`, `--cpus`, `--xmx` change them
  and are recorded. Removing the container is the hard-timeout kill.
- The provider key is read from the environment of the runner (`ANTHROPIC_API_KEY`, ...; `--key-env NAME` adds one,
  e.g. a proxy key) and given to the CLI exec only: never written to a file in the container or to the results. The
  CLI's `bash` tool does not inherit `*KEY*` variables.
- `settings.json` is the benchmark profile, passed with `--settings`; the CLI runs with an empty home
  (`-Djllm.home=/jllm/home`), so `~/.jllm` is not read. No fast provider (auto mode never runs the classifier), web
  fetch/search, MCP, REST and sub-agents (`task`) denied (decision: sub-agents are off for comparability with
  single-agent harnesses), file tools allowed under `/testbed` and `/tmp`, `bash` allowed (a regex on a shell command
  is a guard rail; the container is the jail), no plugins, no instruction files. A denied call
  (`deniedCount` in `--json-result`) keeps the outcome: the patch is still scored and the count is in the Denied column. SHA-256 of settings, jar, JRE and system
  prompt are in the run info.
- History: the instance image is cut at its `SWE-bench` setup commit (on top of `base_commit`); the runner removes
  remotes and refs, expires the reflog, runs `git gc --prune=now` and fails the instance (`setup_failed`) unless
  `git rev-list --all` equals `git rev-list HEAD`. The patch (`git add -A`, `git diff --cached --binary`, without
  `.jllm/`, `__pycache__/`, `*.pyc`, `.pytest_cache/`, `*.egg-info/`, `build/`, `dist/`, `.tox/`, `.venv/`) is taken also
  after a crash or a timeout; size and file count are in the summary.
- The host path (`--fake edits --backend host --instances FILE --source <local repo>`) exists for the offline
  fixture test only; it fetches `base_commit` alone (`git fetch --depth 1`) and leaves no remote.

## Fake modes

`--fake` (alone = `gold`) uses the fake provider, no model: `gold` replays the instance's gold `patch`
(`write_file` `/tmp/gold.patch`, then `bash` `git apply`; scored, expected 100% resolved), `noop` answers `done`
(empty patch, 0 resolved), `edits` writes the instance field `fake_edits` (fixture tests). Fake runs are scored, stay
out of the benchmark index and are marked `fake` in the summary.

## Runs, limits, resume

- No cost caps by default: a per-task cap scores a correct task as failed after the fact and a run cap skips
  instances. `--max-task-cost` / `--max-run-cost` are opt-in; such a run is marked **capped** and is never a benchmark
  result. `--max-turns` (default 150) and `--timeout` (default 1800 s) are harness configuration and recorded.
- `--trials N`: one `predictions.jsonl` per trial, each scored separately; the summary has the mean resolved rate,
  pass@k and pass^k.
- `--workers N` (default `min(2, proposal)`, proposal `min(CPUs/2, memory GB/4)` read from `docker info`) runs N
  containers in parallel. Never next to a `jllm-eval` run. `--score-workers` sizes the official harness (default
  `min(2, proposal)`); scoring uses `--cache_level env` and warns when the Docker root has under 150 GB free.
- `--resume RUN_ID` runs only the instances and trials without a final result and keeps the original parameters (a
  change is refused). A run with unfinished instances is **incomplete**: not scored, not reported as final. When the
  provider answers with a usage limit or quota error the run stops without retrying, leaves the interrupted and the
  remaining instances unfinished, prints the resume command and exits with code 75.
- Partial run (`setup_failed`, e.g. a Docker host read timeout; the run ends **incomplete**, exit code 3, with the
  resume command in the summary): check the Docker host answers (`docker ps`), remove the orphan containers of the
  failed instances (`docker rm -f jllm-swe-<run-id>-t<trial>-<instance>`), then resume the run from the runner page.
  Only the unfinished instances rerun; finished ones are kept, and scoring runs once all are final. Do not pass the original options again (a change is refused),
  but set the same environment variables as the original run (API key, `DOCKER_HOST`, proxy / base URL settings; the
  runner's Environment page): they are not stored in `run.json`.
- Exit codes: 0 ok, 1 failed, 2 bad options, 3 unfinished instances, 75 usage limit, 130 interrupted. Stopping the
  job kills the worker process: on Linux and macOS the containers of the running instances are removed on the way out,
  on Windows they may stay (`docker ps`, `docker rm -f`).
- Scoring runs the official harness per trial and writes `resolved` / `unresolved` / `error` per
  instance into `run.json`; its `report` label becomes "Resolved" (the summary shows "Resolved: x/n"). Before it the column is "Patch" (a non-empty patch is not
  a pass). The default dataset is SWE-bench Verified Mini, 50 tasks (`MariusHobbhahn/swe-bench-verified-mini`; `--dataset` selects another, e.g. `princeton-nlp/SWE-bench_Verified` or `princeton-nlp/SWE-bench_Lite`).

## Disk

`--prune-images` (default on, `--no-prune-images` keeps them) removes the prebuilt instance images no longer needed: right
after each instance when the run is not scored, otherwise after scoring (the harness needs them). An image still in use
is skipped. A resume or a rerun pulls the removed images again. The base and environment images of the harness
(`--cache_level env`) are not touched.

## Network

`--net closed` (default) runs the agent in an `--internal` docker network where only the model endpoint is reachable
(`--network NAME` required, checked). `--net open` gives the container the internet (`--network NAME` optional,
default `bridge`): the agent can download anything, so the run is **not isolated**; `run.json` records
`"isolated": false`. Default closed. A resume keeps the original value.

## Account

A Claude Teams subscription is not API credit. A run needs an API key (or a LiteLLM proxy with its own key and budget).
Check which one you have before the first real run; usage of a limited account can be blocked for days when exhausted,
which is why nothing large starts by default.

Docker: the docker CLI with the `DOCKER_HOST` the eval runner selects (secrets reach an exec as `-e NAME`, the value in the environment of the docker process only). x86_64 only: no ARM
image builds.
