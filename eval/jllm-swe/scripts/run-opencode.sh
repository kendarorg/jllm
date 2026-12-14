#!/usr/bin/env bash
# Reference run: opencode (public coding agent) on the same SWE-bench instances, inside the instance containers (never on the
# host), scored with the same official harness as run-jllm and run-mini, so the results are comparable. The model is any
# OpenAI-compatible endpoint (llama.cpp, vLLM, ...). Docker: DOCKER_HOST, else the local daemon. A key, if the endpoint
# needs one, from the environment (OPENCODE_ENDPOINT_KEY), never from options.
# Runs in batches (default: --workers instances): each batch is agent + scoring + image pruning before the next starts.
# Results: <out>/batch-NN/ and a total at the end.
#   run-opencode.sh --model Qwen4-35B-A3B --base-url http://192.168.1.126:8080/v1 --limit 1     # dry run
#   run-opencode.sh --model Qwen4-35B-A3B --base-url http://192.168.1.126:8080/v1 --workers 3
#   run-opencode.sh --resume results/opencode/20261215-090000 ...   # finish an interrupted run (same options and environment)
# Options: --model M, --base-url URL (both required), --limit N (the first N instances, sorted by id), --workers N (2),
#          --dataset D (default MariusHobbhahn/swe-bench-verified-mini), --split S (test), --resume DIR, --score-workers N (1),
#          --no-score, --timeout SEC (7200 per task), --memory M (4g), --cpus N (2), --batch-size N (default = --workers),
#          --network NAME (bridge: the endpoint is on the LAN and opencode fetches its provider package), --context N (131072),
#          --max-output N (16384), --opencode-version V ("latest/download", or "download/vX.Y.Z" to pin),
#          --no-prune-images (default: images are removed after scoring, or after the agent phase with --no-score)
# Profile: file and shell tools allowed, web and sub-agents denied (as the jllm profile), no updates, no sharing.
set -uo pipefail
command -v uv >/dev/null || { [ -x "$HOME/.local/bin/uv" ] && export PATH="$HOME/.local/bin:$PATH"; } || true
command -v uv >/dev/null || { echo "ERROR: uv not found (https://docs.astral.sh/uv/)" >&2; exit 1; }
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODEL=""; BASE_URL=""; LIMIT=""; WORKERS=2; DATASET="MariusHobbhahn/swe-bench-verified-mini"; SPLIT="test"; RESUME=""
SCORE_WORKERS=1; SCORE=1; TIMEOUT=7200; MEMORY=4g; CPUS=2; PRUNE=1; SIZE=0; NETWORK=bridge; CONTEXT=131072; MAXOUT=16384
VERSION="latest/download"
while [ $# -gt 0 ]; do
  case "$1" in
    --model) MODEL="$2"; shift 2;;
    --base-url) BASE_URL="$2"; shift 2;;
    --limit) LIMIT="$2"; shift 2;;
    --workers) WORKERS="$2"; shift 2;;
    --dataset) DATASET="$2"; shift 2;;
    --split) SPLIT="$2"; shift 2;;
    --resume) RESUME="$2"; shift 2;;
    --score-workers) SCORE_WORKERS="$2"; shift 2;;
    --no-score) SCORE=0; shift;;
    --timeout) TIMEOUT="$2"; shift 2;;
    --memory) MEMORY="$2"; shift 2;;
    --cpus) CPUS="$2"; shift 2;;
    --batch-size) SIZE="$2"; shift 2;;
    --network) NETWORK="$2"; shift 2;;
    --context) CONTEXT="$2"; shift 2;;
    --max-output) MAXOUT="$2"; shift 2;;
    --opencode-version) VERSION="$2"; shift 2;;
    --no-prune-images) PRUNE=0; shift;;
    *) echo "ERROR: unknown option $1" >&2; exit 2;;
  esac
done
[ -n "$MODEL" ] && [ -n "$BASE_URL" ] || { echo "ERROR: --model and --base-url are required" >&2; exit 2; }
OUT="${RESUME:-$HERE/../results/opencode/$(date +%Y%m%d-%H%M%S)}"
mkdir -p "$OUT"
cd "$HERE"; uv sync --quiet
DOCKER_HOST="$(uv run python -m jllm_eval_common.dockerhost | tr -d '\r')" || exit 1; export DOCKER_HOST
mapfile -t IDS < <(uv run python scripts/list_ids.py --dataset "$DATASET" --split "$SPLIT" ${LIMIT:+--limit "$LIMIT"} | tr -d '\r')
[ "$SIZE" -gt 0 ] || SIZE="$WORKERS"  # a batch of exactly --workers instances keeps every worker busy
echo "opencode: model=$MODEL endpoint=$BASE_URL dataset=$DATASET ${#IDS[@]} instances, batches of $SIZE, workers=$WORKERS out=$OUT"
BATCHES=(); FAIL=0
for ((i = 0; i < ${#IDS[@]}; i += SIZE)); do
  B="$OUT/batch-$(printf %02d $((i / SIZE + 1)))"; BATCHES+=("$B")
  [ ! -f "$B/summary.md" ] || { echo "=== $B done, skipped"; continue; }
  CHUNK=("${IDS[@]:i:SIZE}"); IA=(); for id in "${CHUNK[@]}"; do IA+=(--id "$id"); done
  echo "=== $(basename "$B"): ${CHUNK[*]}"
  mkdir -p "$B"
  # Instances already in the batch's preds.json are skipped by the runner itself.
  run_agent() { uv run python scripts/opencode_run.py --out "$B" "${IA[@]}" --dataset "$DATASET" --split "$SPLIT" --model "$MODEL" \
    --base-url "$BASE_URL" --workers "$WORKERS" --timeout "$TIMEOUT" --memory "$MEMORY" --cpus "$CPUS" --network "$NETWORK" \
    --context "$CONTEXT" --max-output "$MAXOUT" --version "$VERSION"; }
  if ! run_agent; then
    echo "WARN: $B agent phase failed, retrying once" >&2
    run_agent || { FAIL=1; echo "WARN: $B agent phase failed again (rerun with --resume $OUT)" >&2; }
  fi
  if [ "$SCORE" = 1 ]; then
    PA=(); [ "$PRUNE" != 1 ] || PA=(--prune)
    run_score() { uv run python scripts/mini_score.py --out "$B" --dataset "$DATASET" --split "$SPLIT" --model "$MODEL" \
      --agent opencode --workers "$SCORE_WORKERS" "${PA[@]}"; }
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
