# SWE-bench runner: acceptance and clean-container checks

Runner `eval/jllm-swe` is implemented with offline tests and a Docker e2e. Acceptance is run by the user, never during a
model eval:

- [ ] Official harness alone on gold, 5 Verified Mini ids -> 5/5 resolved.
- [ ] `run.sh --fake --id ...` on the same 5 -> 5/5 resolved, `deniedCount` 0, no host file touched outside results.
- [ ] `run.sh --fake noop` -> 0/5, empty patches handled.
- [ ] Resume after kill: each instance once in `predictions.jsonl`, same score.
- [ ] Align turn/time defaults and cache-write prices with published baselines.

Risks: Java in arbitrary containers (memory, startup). Windows with dockerd in WSL via `localhost:2375` returns empty
`docker run/exec` output: run inside WSL or use mirrored networking.

## Context

Run the unchanged jllm harness against SWE-bench (and Terminal-Bench/Harbor, see the Harbor issue). Entry point:
`jllm-cli --prompt` in `--mode auto`; the container is the sandbox, never `--sandbox docker` inside it. Fixed per run and
recorded: model, `--system-prompt*`, `--small-model`, max turns, timeout, jllm commit. Cost caps live in the runner only
and are opt-in: a capped run is marked and is never a benchmark result. Never run benchmark jobs during an
`eval/jllm-eval` run (also not `--workers` > 1 next to one). Scripts must not leave run ids or keys in the calling
PowerShell session. Done when tests are green on all three OS and the acceptance steps pass.
