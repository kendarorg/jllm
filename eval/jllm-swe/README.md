# jllm-swe

SWE-bench runner for the unchanged jllm harness. Per instance and trial: a container of the official instance image
(repo at `base_commit` in `/testbed`, environment installed), the jllm-cli jar and a Linux JRE copied in under `/jllm`,
`jllm-cli --mode auto --sandbox none --workdir /testbed --settings /jllm/settings.json --prompt <issue text>`, then
`git diff` as the patch. Output: `eval/results/swe/<run>/` with `run.json`, `summary.md`, `trial-N/predictions.jsonl`
(official format) and `trial-N/instances/<id>/`. Limits, summary and the history index come from
[`../common`](../common).

```
scripts/run-jllm.sh --fake                      # gold replay, 3 instances, scored: checks the plumbing (no model)
scripts/run-jllm.sh --fake noop --limit 5       # empty patches: 0 resolved
scripts/run-jllm.sh --provider anthropic --model <id> --network jllm-eval --limit 3     # real run
scripts/run-jllm.sh --resume <run-id>           # finish an interrupted or quota-stopped run
uv run pytest                              # offline; e2e tests need the jar and Java 21+; the docker test needs a daemon
```

Built for small machines: `run-jllm` runs the instances in batches of `--workers` instances (5 without `--workers`; `--batch-size N` overrides, `--batch-size 0` = one single run).
Each batch is its own run (`<timestamp>-bNN`), scored and pruned before the next starts, so the Docker disk holds only one
batch of instance images; the total is printed at the end. `--limit N` takes the first N instances sorted by id. `--fake`,
`--id`, `--instances` and `--resume` run as one single run: resume a batch with `--resume <timestamp>-bNN`.
`scripts/run-mini.sh|.ps1` does the same for the mini-SWE-agent reference run (same instances, same limits, same scorer;
see the header of the script).
`scripts/run-opencode.sh|.ps1` does the same for opencode (public coding agent): it runs in the instance containers like jllm
(binary cached on the runner side and copied in, SHA-256 recorded in `run.json`), against any OpenAI-compatible endpoint
(`--model M --base-url URL`), with file/shell tools allowed and web and sub-agents denied. The container network defaults to
`bridge` (open): the endpoint is on the LAN and opencode fetches its provider package on first use. Output:
`eval/results/opencode/<stamp>/batch-NN/`, scored by the same `mini_score.py` (`--agent opencode`).

`run-jllm.ps1` takes the same options. On a terminal without `--limit` / `--id` it asks how many instances (default 3,
without `--yes` at most 20), how many trials (default 1; fake runs always 1) and the worker counts, prints the plan with
a cost **estimate** and asks `Continue? [y/N]` (default No). Without a terminal, in CI or with `--yes` there are no
questions and `--limit` or `--id` is required: a run never takes the whole dataset by default.

## Full run on a remote Docker host (PowerShell)

All 50 instances of the default dataset, jllm first, then the mini-SWE-agent reference, one after the other (never in
parallel, and never next to a `jllm-eval` run). Tested on a remote daemon with 6 CPUs and 16 GB: 3 workers made the daemon
stop answering (setup timeouts, a stuck container); **2 workers** ran without hangs.

```powershell
$env:DOCKER_HOST = "tcp://192.168.1.45:2375"      # the remote daemon
$env:ANTHROPIC_API_KEY = "<key>"
$env:PRICE_INPUT = "0.10"; $env:PRICE_OUTPUT = "0.50"; $env:PRICE_CACHE_READ = "0.01"; $env:PRICE_CACHE_WRITE = "0.125"  # USD per 1M tokens, for the cost figures

.\scripts\run-jllm.ps1 --provider anthropic --model claude-haiku-5-5 --net open --workers 2 --score-workers 1 --trials 1 --limit 50 --batch-size 5 --yes
.\scripts\run-mini.ps1 --model anthropic/claude-haiku-5-5 --workers 2 --score-workers 1 --limit 50 --batch-size 5 --max-turns 50 --memory 2g --cpus 2

Remove-Item Env:ANTHROPIC_API_KEY, Env:DOCKER_HOST, Env:PRICE_INPUT, Env:PRICE_OUTPUT, Env:PRICE_CACHE_READ, Env:PRICE_CACHE_WRITE
```

- Sizing: `min(CPUs / 2, memory GB / 4)` workers (each jllm container 4 GB / 2 CPUs, mini 2 GB / 2 CPUs).
- A batch that fails is retried once (jllm: `--resume`; mini: agent and scoring step). A batch that still fails is listed
  with the command to resume it; the totals (`<stamp>-total.md`, mini: `total.md`) are written at the end.
- Scoring lists every container on the daemon. A stuck `jllm-swe-*` container makes it time out; the error line names the
  cause and the traceback goes to `trial-N/harness-error.log`. Remove the container
  (`docker rm -f <name>`), then `--resume <run-id>`.

## Safety and fixed profile

- The agent never runs on the host. A run with a real model needs the container backend and `--network NAME`, a Docker
  network created with `--internal` where only the model endpoint is reachable (for instance a LiteLLM proxy attached
  to it and to the outside; use `--base-url http://litellm:4000`). The runner refuses a network that is not internal.
  Fake runs use `network_mode=none`. The summary records `network: model-endpoint-only` or `none`.
- No bind mounts (the daemon may be remote, `DOCKER_HOST=tcp://...`): files go in with `put_archive`, out with
  `get_archive`. Exec output and exit status are read through files, so a daemon behind `wslrelay` (empty output, exit
  0) cannot hide a failure. The container has 4 GB (JVM `-Xmx1g`), 2 CPUs; `--memory`, `--cpus`, `--xmx` change them
  and are recorded. Removing the container is the hard-timeout kill.
- The provider key is read from the environment of the runner (`ANTHROPIC_API_KEY`, ...; `--key-env NAME` adds one,
  e.g. a proxy key) and given to the CLI exec only: never written to a file in the container or to the results. The
  CLI's `bash` tool does not inherit `*KEY*` variables.
- `settings.json` is the benchmark profile, passed with `--settings`; the CLI runs with an empty home
  (`-Djllm.home=/jllm/home`), so `~/.jllm` is not read. No fast provider (auto mode never runs the classifier), web
  fetch/search, MCP, REST and sub-agents (`task`) denied (decision: sub-agents are off for comparability with
  single-agent harnesses), file tools allowed under `/testbed` and `/tmp`, `bash` allowed (a regex on a shell command
  is a guard rail; the container is the jail), no plugins, no instruction files. Any denied call
  (`deniedCount` in `--json-result`) makes the instance a `setup_error`. SHA-256 of settings, jar, JRE and system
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
  result. `--max-turns` (default 50) and `--timeout` (default 1800 s) are harness configuration and recorded.
- `--trials N`: one `predictions.jsonl` per trial, each scored separately; the summary has the mean resolved rate,
  pass@k and pass^k.
- `--workers N` (default 2; asked on a terminal, proposal `min(CPUs/2, memory GB/4)` read from `docker info`) runs N
  containers in parallel. Never next to a `jllm-eval` run. `--score-workers` sizes the official harness (default
  `min(2, proposal)`); scoring uses `--cache_level env` and warns when the Docker root has under 150 GB free.
- `--resume RUN_ID` runs only the instances and trials without a final result and keeps the original parameters (a
  change is refused). A run with unfinished instances is **incomplete**: not scored, not reported as final. When the
  provider answers with a usage limit or quota error the run stops without retrying, leaves the interrupted and the
  remaining instances unfinished, prints the resume command and exits with code 75.
- Partial run (`setup_failed`, e.g. a Docker host read timeout; the run ends **incomplete**, exit code 3, with the
  resume command in the summary): check the Docker host answers (`docker ps`), remove the orphan containers of the
  failed instances (`docker rm -f jllm-swe-<run-id>-t<trial>-<instance>`), then run
  `.\.venv\Scripts\jllm-swe.exe --resume <run-id>` from `eval/jllm-swe`. Only the unfinished instances rerun; finished
  ones are kept, and scoring runs once all are final. Do not pass the original options again (a change is refused),
  but set the same environment variables as the original run (API key, `DOCKER_HOST`, proxy / base URL settings): they
  are not stored in `run.json`.
- Exit codes: 0 ok, 1 failed, 2 bad options, 3 unfinished instances, 75 usage limit, 130 interrupted.
- Scoring (`jllm_swe.score`) runs the official harness per trial and writes `resolved` / `unresolved` / `error` per
  instance into `run.json` and the summary ("Resolved: x/n"). Before it the column is "Patch" (a non-empty patch is not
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
`"isolated": false`. On a terminal without `--net` the runner asks (default closed). A resume keeps the original value.

## Account

A Claude Teams subscription is not API credit. A run needs an API key (or a LiteLLM proxy with its own key and budget).
Check which one you have before the first real run; usage of a limited account can be blocked for days when exhausted,
which is why nothing large starts by default.

Docker: the daemon from `DOCKER_HOST`, else the local one (see `jllm_eval_common.dockerhost`). x86_64 only: no ARM image
builds.
