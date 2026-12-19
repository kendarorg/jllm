# SWE-bench runner: acceptance and clean-container checks

Runner `eval/jllm-swe` is implemented with offline tests and a Docker e2e. Acceptance is run by the user, never during a
model eval:

- [ ] Official harness alone on gold, 5 Verified Mini ids -> 5/5 resolved.
- [ ] `run.sh --fake --id ...` on the same 5 -> 5/5 resolved, `deniedCount` 0, no host file touched outside results.
- [ ] `run.sh --fake noop` -> 0/5, empty patches handled.
- [ ] `git rev-list --all` equals `git rev-list HEAD` in a container.
- [ ] First real run: `--provider ... --network <internal net> --limit 3`, 1 trial (a Teams subscription is not API credit).
- [ ] Resume after kill: each instance once in `predictions.jsonl`, same score.
- [ ] Then ~20 instances, then all 50.
- [ ] `eval/common` pytest green on Linux and macOS; `chmod +x` on `.sh` at commit.
- [ ] `--sandbox none` and `install.sh` (size, startup) in clean Ubuntu/Debian containers.
- [ ] Align turn/time defaults and cache-write prices with published baselines.

Risks: Java in arbitrary containers (memory, startup). Windows with dockerd in WSL via `localhost:2375` returns empty
`docker run/exec` output: run inside WSL or use mirrored networking.

## Context

Run the unchanged jllm harness against SWE-bench (and Terminal-Bench/Harbor, see the Harbor issue). Entry point:
`jllm-cli --prompt` in `--mode auto`; the container is the sandbox, never `--sandbox docker` inside it. Fixed per run and
recorded: model, `--system-prompt*`, `--small-model`, max turns, timeout, jllm commit. Cost caps live in the runner only
and are opt-in: a capped run is marked and is never a benchmark result. Never run benchmark jobs during an
`eval/jllm-eval` run (also not `--workers` > 1 next to one). Scripts must not leave run ids or keys in the calling
PowerShell session. Done when tests are green on all three OS, acceptance steps pass and 20 instances are scored.
