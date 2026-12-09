#!/usr/bin/env bash
# One command for a SWE-bench run of the jllm harness: asks how much to run, runs the agent in the instance
# containers (never on the host), scores with the official harness.
#   run.sh --fake                                        # gold replay of 3 instances, scored: checks the plumbing
#   run.sh --fake noop --limit 5                         # empty patches: 0 resolved
#   run.sh --provider anthropic --model claude-haiku-5-5 --network jllm-eval --limit 3
#   run.sh --provider anthropic --model claude-haiku-5-5 --net open --limit 3   # internet reachable, not isolated
#   run.sh --resume 20261207-101500                      # finish an interrupted run
# On a terminal without --limit/--id it asks (default 3 instances, 1 trial) and asks to confirm; without a terminal
# (or with --yes) --limit or --id is required. Keys come from the environment (ANTHROPIC_API_KEY, ...), never from
# options. All options: run.sh --help. Docker: DOCKER_HOST, else the local daemon.
set -euo pipefail
command -v uv >/dev/null || { [ -x "$HOME/.local/bin/uv" ] && export PATH="$HOME/.local/bin:$PATH"; } || true
command -v uv >/dev/null || { echo "ERROR: uv not found (https://docs.astral.sh/uv/)" >&2; exit 1; }
cd "$(dirname "${BASH_SOURCE[0]}")/.."
uv sync --quiet
exec uv run jllm-swe "$@"
