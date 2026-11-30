# Plan: standard harness benchmarks (Terminal-Bench/Harbor, SWE-bench)

NO RETROCOMPATIBILITY

## Goal
Run the unchanged jllm agent harness against public agent benchmarks and report comparable scores.
Out of scope: `/v1/chat/completions` facade, MCP server, changes to `core/jllm-eval` (own in-process suite).
Folder layout and build wiring: `plans/evalfolder.md`.

## Status
Done: headless CLI contract (exit codes, `--json-result`, `--timeout`; `jllm-cli/README.md`), `--sandbox none`
(only with `--mode auto`), `eval/common/install.sh` (pinned Temurin JRE) and the helpers `result.py`, `budget.py`,
`report.py`, `runinfo.py`, `dockerhost.py`. `--sandbox none` and `install.sh` not checked in a real container.
- Decided (D11): the hard cost cap lives in the runner only (`eval/common/budget.py`), not in `jllm-cli`.
- Open: tasks below; the adapter does not enforce the cap yet; turn/time defaults and cache-write prices to align with
  published baselines; check `--sandbox none` and `install.sh` (size, startup) in clean Ubuntu/Debian containers;
  Linux/macOS test runs.

## Design
Benchmark starts a container, installs and runs the agent with a task prompt (no human, no approvals), checks end state (agent text ignored).
Entry point: `jllm-cli --prompt` in `--mode auto`; the container is the sandbox. Never `--sandbox docker` inside it.
Fixed per run and recorded (not tuned per task): model, `--system-prompt*`, `--small-model`, max turns, timeout, jllm commit.
Model(s) and budget are not fixed in the plan: passed as run parameters and recorded with each run.
Hard per-task cost cap in the adapter. Same turn/time limits as published baselines; record deviations.

## Tasks
1. SWE-bench runner (`eval/jllm-swe/`), first benchmark: per instance, repo at `base_commit`, CLI `--mode auto --workdir /testbed`,
   `git diff` as patch; write `predictions.jsonl`; score with official harness; Verified subset (~20) then 500.
   Prompt contains only the issue text.
2. Harbor adapter (`eval/jllm-harbor/`), second: `JllmAgent(BaseInstalledAgent)`; `run()` executes
   `java -jar jllm.jar --mode auto --workdir <cwd> --prompt <instruction> --max-turns N --timeout T --json-result /logs/jllm-result.json`;
   key via env only; parse result into Harbor token/cost fields; optional ATIF trajectory later; smoke 3-5 tasks, then full set.
   Record model, commit, limits, pass rate, cost per task in `eval/results/harbor/`.
3. Done criteria: tests green on all three OS; 20 SWE-bench Verified instances scored (task 1); 5 Terminal-Bench tasks end to end with score and cost (task 2).

## Rules and risks
- Never run benchmark jobs during a `core/jllm-eval` run.
- Main risk: Java in arbitrary containers (memory, startup).
- Windows with dockerd inside WSL reached through `localhost:2375` (`wslrelay.exe`): API calls work, but output of
  `docker run`/`docker exec`/`docker compose exec` comes back empty with exit 0 (`docker logs` has it). Runners must
  run inside WSL (unix socket), or WSL must use `networkingMode=mirrored`; the daemon probe should reject an endpoint
  that loses attached output (`docker run --rm IMAGE echo` must print).
- Scripts must not leave run ids or keys in the calling PowerShell session: new run id per run unless given, key asked
  on every run.
