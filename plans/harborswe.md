# Plan: standard harness benchmarks (open items)

NO RETROCOMPATIBILITY

Run the unchanged jllm harness against Terminal-Bench/Harbor and SWE-bench. Layout: [evalfolder](evalfolder.md).
Done: headless CLI contract (`--json-result`, `--timeout`), `--sandbox none` (only with `--mode auto`),
`eval/common` helpers (`install.sh`, `result.py`, `budget.py`, `report.py`, `runinfo.py`, `dockerhost.py`).
Decided: cost caps live in the runner only (`eval/common/budget.py`), `jllm-cli` stays unchanged. Caps are opt-in: a
capped run is marked so and is never a benchmark result; the size of a run is set before it starts (instances x trials).
Entry point: `jllm-cli --prompt` in `--mode auto`; the container is the sandbox, never `--sandbox docker` inside it.
Fixed per run and recorded: model, `--system-prompt*`, `--small-model`, max turns, timeout, jllm commit.

## Open tasks

1. SWE-bench runner (`eval/jllm-swe/`): implemented and made safe (container backend with the instance image, history
   strip, fixed settings profile, fake modes `gold`/`noop`/`edits`, diff collection, trials, workers, resume,
   questions before a run, scoring merge; default dataset SWE-bench Verified Mini, 50 tasks, `--dataset` selects another).
   Offline tests and the marked Docker e2e (`--fake gold`, one Lite instance) are green. Acceptance, run by the user,
   in this order:
   1. official harness alone on gold: `python -m swebench.harness.run_evaluation --predictions_path gold --max_workers 1
      --instance_ids <5 Verified Mini ids> --run_id validate-gold` -> 5/5 resolved (checks the daemon and images);
   2. `run.sh --fake --id ...` on the same 5 (two from one repo) -> 5/5 resolved, `deniedCount` 0, no host file
      touched outside the results folder;
   3. `run.sh --fake noop` -> 0/5 resolved, empty patches handled;
   4. `git rev-list --all` equals `git rev-list HEAD` in a container of step 2 (the runner already fails the instance
      otherwise);
   5. a first real run: `--provider ... --network <internal net> --limit 3`, 1 trial, no cost caps. Check first which
      one the user has: a Teams subscription is not API credit;
   6. resume: kill a fake run after the first instance, `--resume` it: every instance once in `predictions.jsonl`, same
      score as an uninterrupted run;
   then a Verified Mini subset (~20), then all 50.
2. Harbor adapter (`eval/jllm-harbor/`): `JllmAgent(BaseInstalledAgent)`; `run()` executes
   `java -jar jllm.jar --mode auto --workdir <cwd> --prompt <instruction> --max-turns N --timeout T --json-result /logs/jllm-result.json`;
   key via env only; parse result into Harbor token/cost fields; smoke 3-5 tasks, then full set. Record model, commit,
   limits, pass rate, cost per task in `eval/results/harbor/`.
3. Enforce the per-task cost cap in the adapter (not enforced yet); align turn/time defaults and cache-write prices
   with published baselines.
4. Check `--sandbox none` and `install.sh` (size, startup) in clean Ubuntu/Debian containers; Linux/macOS test runs.
5. Done criteria: tests green on all three OS; acceptance 1-6 of task 1 passed; 20 SWE-bench instances scored; 5 Terminal-Bench tasks end to
   end with score and cost.

## Rules and risks

- Never run benchmark jobs during a `eval/jllm-eval` run (also not `--workers` > 1 next to one).
- Main risk: Java in arbitrary containers (memory, startup).
- Windows with dockerd inside WSL reached through `localhost:2375` (`wslrelay.exe`): output of `docker run`/`docker
  exec`/`docker compose exec` comes back empty with exit 0. Runners must run inside WSL (unix socket), or WSL must use
  `networkingMode=mirrored`. `eval/jllm-swe` is safe against it (exec output and status are read through files with
  `get_archive`); the Harbor adapter must do the same or reject such an endpoint.
- Scripts must not leave run ids or keys in the calling PowerShell session.
