# jllm-swe

SWE-bench runner for the unchanged jllm harness. Per instance and trial: a container of the official instance image
(repo at `base_commit` in `/testbed`, environment installed), the jllm-cli jar and a Linux JRE copied in under `/jllm`,
`jllm-cli --mode auto --sandbox none --workdir /testbed --settings /jllm/settings.json --prompt <issue text>`, then
`git diff` as the patch. Output: `eval/results/swe/<run>/` with `run.json`, `summary.md`, `trial-N/predictions.jsonl`
(official format) and `trial-N/instances/<id>/`. Limits, summary and the history index come from
[`../common`](../common).

```
scripts/run.sh --fake                      # gold replay, 3 instances, scored: checks the plumbing (no model)
scripts/run.sh --fake noop --limit 5       # empty patches: 0 resolved
scripts/run.sh --provider anthropic --model <id> --network jllm-eval --limit 3     # real run
scripts/run.sh --resume <run-id>           # finish an interrupted or quota-stopped run
uv run pytest                              # offline; e2e tests need the jar and Java 21+; the docker test needs a daemon
```

`run.ps1` takes the same options. On a terminal without `--limit` / `--id` it asks how many instances (default 3,
without `--yes` at most 20), how many trials (default 1; fake runs always 1) and the worker counts, prints the plan with
a cost **estimate** and asks `Continue? [y/N]` (default No). Without a terminal, in CI or with `--yes` there are no
questions and `--limit` or `--id` is required: a run never takes the whole dataset by default.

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
