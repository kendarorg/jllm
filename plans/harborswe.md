# Plan: standard harness benchmarks (open items)

NO RETROCOMPATIBILITY

Run the unchanged jllm harness against Terminal-Bench/Harbor and SWE-bench. Layout: [evalfolder](evalfolder.md).
Done: headless CLI contract (`--json-result`, `--timeout`), `--sandbox none` (only with `--mode auto`),
`eval/common` helpers (`install.sh`, `result.py`, `budget.py`, `report.py`, `runinfo.py`, `dockerhost.py`).
Decided: the hard cost cap lives in the runner only (`eval/common/budget.py`), `jllm-cli` stays unchanged.
Entry point: `jllm-cli --prompt` in `--mode auto`; the container is the sandbox, never `--sandbox docker` inside it.
Fixed per run and recorded: model, `--system-prompt*`, `--small-model`, max turns, timeout, jllm commit.

## Open tasks

1. SWE-bench runner (`eval/jllm-swe/`): per instance, repo at `base_commit`, CLI `--mode auto --workdir /testbed`,
   `git diff` as patch; write `predictions.jsonl`; score with the official harness; Verified subset (~20) then 500.
   Prompt contains only the issue text.
   Step 1 done (`eval/jllm-swe`): runner + `--fake` smoke with the fake provider (offline, tests green on Windows).
   Left: Verified dataset download (JSONL), per-instance Docker images (run in WSL), scoring run, real model.
2. Harbor adapter (`eval/jllm-harbor/`): `JllmAgent(BaseInstalledAgent)`; `run()` executes
   `java -jar jllm.jar --mode auto --workdir <cwd> --prompt <instruction> --max-turns N --timeout T --json-result /logs/jllm-result.json`;
   key via env only; parse result into Harbor token/cost fields; smoke 3-5 tasks, then full set. Record model, commit,
   limits, pass rate, cost per task in `eval/results/harbor/`.
3. Enforce the per-task cost cap in the adapter (not enforced yet); align turn/time defaults and cache-write prices
   with published baselines.
4. Check `--sandbox none` and `install.sh` (size, startup) in clean Ubuntu/Debian containers; Linux/macOS test runs.
5. Done criteria: tests green on all three OS; 20 SWE-bench Verified instances scored; 5 Terminal-Bench tasks end to
   end with score and cost.

## Rules and risks

- Never run benchmark jobs during a `eval/jllm-eval` run.
- Main risk: Java in arbitrary containers (memory, startup).
- Windows with dockerd inside WSL reached through `localhost:2375` (`wslrelay.exe`): output of `docker run`/`docker
  exec`/`docker compose exec` comes back empty with exit 0. Runners must run inside WSL (unix socket), or WSL must use
  `networkingMode=mirrored`; the daemon probe should reject an endpoint that loses attached output.
- Scripts must not leave run ids or keys in the calling PowerShell session.
