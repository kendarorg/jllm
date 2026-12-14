#!/usr/bin/env bash
# One command for a SWE-bench run of the jllm harness: runs the agent in the instance containers (never on the host), scores
# with the official harness. Built for small machines: by default the instances run in batches of --workers N instances (5 without --workers; --batch-size N overrides), each
# batch its own run, scored and pruned (--prune-images) before the next starts, so the Docker disk holds one batch of images.
#   run-jllm.sh --fake                                        # gold replay of 3 instances, scored: checks the plumbing
#   run-jllm.sh --fake noop --limit 5                         # empty patches: 0 resolved
#   run-jllm.sh --provider anthropic --model claude-haiku-5-5 --net open --workers 4     # all instances, batches of 4 (= workers, every worker busy)
#   run-jllm.sh --provider anthropic --model claude-haiku-5-5 --net open --limit 3       # the first 3 (sorted by id)
#   run-jllm.sh --provider anthropic --model claude-haiku-5-5 --net open --batch-size 0  # one single run, no batching
#   run-jllm.sh --resume 20261207-101500-b03                  # finish one interrupted run (batches print their run id)
# --fake, --id, --instances, --resume and --batch-size 0 run as one single run (no batching). Keys come from the
# environment (ANTHROPIC_API_KEY, ...), never from options; set the same ones on a resume. All other options:
# run-jllm.sh --help. Docker: DOCKER_HOST, else the local daemon.
set -uo pipefail
command -v uv >/dev/null || { [ -x "$HOME/.local/bin/uv" ] && export PATH="$HOME/.local/bin:$PATH"; } || true
command -v uv >/dev/null || { echo "ERROR: uv not found (https://docs.astral.sh/uv/)" >&2; exit 1; }
cd "$(dirname "${BASH_SOURCE[0]}")/.."
uv sync --quiet
SIZE=5; SIZE_SET=0; WORKERS=0; LIMIT=""; DATASET="MariusHobbhahn/swe-bench-verified-mini"; SPLIT="test"; PASS=(); SINGLE=0
while [ $# -gt 0 ]; do
  case "$1" in
    --batch-size) SIZE="$2"; SIZE_SET=1; shift 2;;
    --workers) WORKERS="$2"; PASS+=("$1" "$2"); shift 2;;
    --limit) LIMIT="$2"; PASS+=("$1" "$2"); shift 2;;
    --dataset) DATASET="$2"; PASS+=("$1" "$2"); shift 2;;
    --split) SPLIT="$2"; PASS+=("$1" "$2"); shift 2;;
    --fake|--id|--instances|--resume|--help|-h) SINGLE=1; PASS+=("$1"); shift;;
    *) PASS+=("$1"); shift;;
  esac
done
# a batch of exactly --workers instances keeps every worker busy
[ "$SIZE_SET" = 0 ] && [ "$WORKERS" -gt 0 ] && SIZE="$WORKERS"
if [ "$SINGLE" = 1 ] || [ "$SIZE" = 0 ]; then exec uv run jllm-swe "${PASS[@]}"; fi
# batches: --limit is applied here (the first N ids), not by jllm-swe
CLEAN=(); skip=0; for x in "${PASS[@]}"; do
  if [ "$skip" = 1 ]; then skip=0; continue; fi
  if [ "$x" = "--limit" ]; then skip=1; continue; fi
  CLEAN+=("$x"); done
mapfile -t IDS < <(uv run python scripts/list_ids.py --dataset "$DATASET" --split "$SPLIT" ${LIMIT:+--limit "$LIMIT"} | tr -d '\r')
echo "${#IDS[@]} instances, batches of $SIZE"
RUNS=(); STAMP=$(date +%Y%m%d-%H%M%S); FAIL=0
for ((i = 0; i < ${#IDS[@]}; i += SIZE)); do
  ARGS=(); for id in "${IDS[@]:i:SIZE}"; do ARGS+=(--id "$id"); done
  RID="$STAMP-b$(printf %02d $((i / SIZE + 1)))"
  echo "=== batch $((i / SIZE + 1)): ${IDS[@]:i:SIZE}"
  if ! uv run jllm-swe --run-id "$RID" --yes "${ARGS[@]}" "${CLEAN[@]}"; then
    echo "WARN: batch $RID did not finish, retrying once (resume)" >&2
    uv run jllm-swe --resume "$RID" --yes "${CLEAN[@]}" || { FAIL=1; echo "WARN: batch $RID failed again: run-jllm.sh --resume $RID" >&2; }
  fi
  RUNS+=("../results/swe/$RID")
done
uv run python scripts/batch_total.py --out "../results/swe/$STAMP-total.md" "${RUNS[@]}"
exit $FAIL
