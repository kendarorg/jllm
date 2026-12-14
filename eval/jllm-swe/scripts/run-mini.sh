#!/usr/bin/env bash
# Reference run: mini-SWE-agent (bash-only, public) on the same SWE-bench instances, scored with the same official
# harness as jllm-swe, so the two results are comparable. Docker: DOCKER_HOST, else the local daemon. Key from the
# environment (ANTHROPIC_API_KEY), never from options.
# Runs in batches (default: --workers instances): each batch is agent + scoring + image pruning before the next starts, so the
# Docker disk holds only one batch of instance images. Results: <out>/batch-NN/ and a total at the end.
#   run-mini.sh --limit 1                                  # dry run
#   run-mini.sh --model anthropic/claude-haiku-5-5 --workers 2
#   run-mini.sh --resume results/mini/20261209-120000      # finish an interrupted run (same environment variables):
#                                                          # batches with a summary.md are skipped
# Options: --model M (litellm name, default anthropic/claude-haiku-5-5), --limit N (the first N instances, sorted by id),
#          --workers N (2), --dataset D (default MariusHobbhahn/swe-bench-verified-mini), --split S (test), --resume DIR,
#          --score-workers N (1), --no-score, --max-turns N (50), --memory M (2g), --cpus N (2), --batch-size N (default = --workers),
#          --no-prune-images (default: images are removed after scoring, or after the agent phase with --no-score)
# Defaults match the jllm-swe run (50 turns, no cost cap, container 2g/2 CPUs); mini-SWE-agent keeps its own 60 s
# per-command timeout (jllm: 1800 s per task).
set -uo pipefail
command -v uv >/dev/null || { [ -x "$HOME/.local/bin/uv" ] && export PATH="$HOME/.local/bin:$PATH"; } || true
command -v uv >/dev/null || { echo "ERROR: uv not found (https://docs.astral.sh/uv/)" >&2; exit 1; }
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODEL="anthropic/claude-haiku-5-5"; LIMIT=""; WORKERS=2; DATASET="MariusHobbhahn/swe-bench-verified-mini"
SPLIT="test"; RESUME=""; SCORE_WORKERS=1; SCORE=1; MAX_TURNS=50; MEMORY=2g; CPUS=2; PRUNE=1; SIZE=0
while [ $# -gt 0 ]; do
  case "$1" in
    --model) MODEL="$2"; shift 2;;
    --limit) LIMIT="$2"; shift 2;;
    --workers) WORKERS="$2"; shift 2;;
    --dataset) DATASET="$2"; shift 2;;
    --split) SPLIT="$2"; shift 2;;
    --resume) RESUME="$2"; shift 2;;
    --score-workers) SCORE_WORKERS="$2"; shift 2;;
    --no-score) SCORE=0; shift;;
    --max-turns) MAX_TURNS="$2"; shift 2;;
    --memory) MEMORY="$2"; shift 2;;
    --cpus) CPUS="$2"; shift 2;;
    --batch-size) SIZE="$2"; shift 2;;
    --no-prune-images) PRUNE=0; shift;;
    *) echo "ERROR: unknown option $1" >&2; exit 2;;
  esac
done
[ -n "${ANTHROPIC_API_KEY:-}" ] || [ "${MODEL#anthropic/}" = "$MODEL" ] || { echo "ERROR: ANTHROPIC_API_KEY not set" >&2; exit 1; }
OUT="${RESUME:-$HERE/../results/mini/$(date +%Y%m%d-%H%M%S)}"
mkdir -p "$OUT"
cat > "$OUT/overrides.yaml" <<YAML
agent:
  step_limit: $MAX_TURNS
  cost_limit: 0
environment:
  run_args: ["--rm", "--memory=$MEMORY", "--cpus=$CPUS"]
YAML
export MSWEA_COST_TRACKING=ignore_errors MSWEA_SILENT_STARTUP=1
cd "$HERE"; uv sync --quiet
mapfile -t IDS < <(uv run python scripts/list_ids.py --dataset "$DATASET" --split "$SPLIT" ${LIMIT:+--limit "$LIMIT"} | tr -d '\r')
[ "$SIZE" -gt 0 ] || SIZE="$WORKERS"  # a batch of exactly --workers instances keeps every worker busy
echo "mini-SWE-agent: model=$MODEL dataset=$DATASET ${#IDS[@]} instances, batches of $SIZE, workers=$WORKERS out=$OUT"
BATCHES=(); FAIL=0
for ((i = 0; i < ${#IDS[@]}; i += SIZE)); do
  B="$OUT/batch-$(printf %02d $((i / SIZE + 1)))"; BATCHES+=("$B")
  [ ! -f "$B/summary.md" ] || { echo "=== $B done, skipped"; continue; }
  CHUNK=("${IDS[@]:i:SIZE}"); RE="^($(IFS='|'; echo "${CHUNK[*]}"))\$"
  echo "=== $(basename "$B"): ${CHUNK[*]}"
  mkdir -p "$B"
  # Existing instances in the batch folder are skipped by mini-SWE-agent itself.
  run_agent() { uvx --from mini-swe-agent mini-extra swebench --subset "$DATASET" --split "$SPLIT" --filter "$RE" \
    -c swebench.yaml -c "$OUT/overrides.yaml" -m "$MODEL" -w "$WORKERS" -o "$B"; }
  if ! run_agent; then
    echo "WARN: $B agent phase failed, retrying once" >&2
    run_agent || { FAIL=1; echo "WARN: $B agent phase failed again (rerun with --resume $OUT)" >&2; }
  fi
  if [ "$SCORE" = 1 ]; then
    PA=(); [ "$PRUNE" != 1 ] || PA=(--prune)
    run_score() { uv run python scripts/mini_score.py --out "$B" --dataset "$DATASET" --split "$SPLIT" --model "$MODEL" \
      --workers "$SCORE_WORKERS" "${PA[@]}"; }
    if ! run_score; then
      echo "WARN: $B scoring failed, retrying once" >&2
      run_score || { FAIL=1; echo "WARN: $B scoring failed again (rerun with --resume $OUT)" >&2; }
    fi
  elif [ "$PRUNE" = 1 ]; then
    uv run python scripts/mini_score.py --out "$B" --dataset "$DATASET" --model "$MODEL" --prune-only
  fi
done
[ "$SCORE" != 1 ] || uv run python scripts/batch_total.py --out "$OUT/total.md" "${BATCHES[@]}" || FAIL=1
exit $FAIL
