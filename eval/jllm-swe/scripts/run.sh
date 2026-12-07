#!/usr/bin/env bash
# One command for a SWE-bench run of the jllm harness: checks, fetches instances, runs the agent, scores.
#   run.sh --id pallets__flask-4045 --provider anthropic --model claude-haiku-5-5 --max-task-cost 1
#   run.sh --fake --id pallets__flask-4045            # no model: checks the plumbing only
# Keys come from the environment (ANTHROPIC_API_KEY, ...), never from options. Prices: PRICE_INPUT/PRICE_OUTPUT.
set -euo pipefail
fail() { echo "ERROR: $*" >&2; exit 1; }
step() { echo "== $*"; }

DATASET=princeton-nlp/SWE-bench_Lite MAX_TURNS=50 TIMEOUT=1800 FAKE=0 NOSCORE=0
IDS=() ; LIMIT= PROVIDER= MODEL= BASE_URL= MAX_TASK= MAX_RUN= RUN_ID=
while [ $# -gt 0 ]; do
  case "$1" in
    --id) IDS+=("$2"); shift 2;;        --limit) LIMIT=$2; shift 2;;
    --dataset) DATASET=$2; shift 2;;    --provider) PROVIDER=$2; shift 2;;
    --model) MODEL=$2; shift 2;;        --base-url) BASE_URL=$2; shift 2;;
    --max-turns) MAX_TURNS=$2; shift 2;; --timeout) TIMEOUT=$2; shift 2;;
    --max-task-cost) MAX_TASK=$2; shift 2;; --max-run-cost) MAX_RUN=$2; shift 2;;
    --run-id) RUN_ID=$2; shift 2;;      --fake) FAKE=1; shift;;
    --no-score) NOSCORE=1; shift;;      -h|--help) sed -n 2,6p "$0"; exit 0;;
    *) fail "unknown option $1";;
  esac
done

PROJ=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
ROOT=$(cd "$PROJ/../.." && pwd)
cd "$PROJ"

step uv
command -v uv >/dev/null || { [ -x "$HOME/.local/bin/uv" ] && export PATH="$HOME/.local/bin:$PATH"; } || true
command -v uv >/dev/null || fail "uv not found (https://docs.astral.sh/uv/)"
uv sync --extra score --quiet

step "java 21+"
JAVA=java
if [ -n "${JAVA_HOME:-}" ]; then for j in "$JAVA_HOME/bin/java" "$JAVA_HOME/bin/java.exe"; do [ -x "$j" ] && JAVA=$j && break; done; fi
V=$("$JAVA" -version 2>&1 | sed -n '1s/[^"]*"\([0-9]*\).*/\1/p')
[ -n "$V" ] || fail "java not found (set JAVA_HOME to a JDK 21+)"
[ "$V" -ge 21 ] || fail "Java $V found, need 21+: set JAVA_HOME"
JH=$(dirname "$(dirname "$(command -v "$JAVA" || echo "$JAVA")")"); export JAVA_HOME=$JH

step "jllm-cli jar"
JAR=$(uv run python -c "from jllm_eval_common.runinfo import find_jar; print(find_jar())" 2>/dev/null) \
  || fail "no jar: build it with  mvn -pl jllm-cli -am package -DskipTests  (in $ROOT) or set JLLM_CLI_JAR"
echo "$JAR"

if [ $NOSCORE = 0 ] && [ $FAKE = 0 ]; then
  step docker
  DH=$(uv run python -m jllm_eval_common.dockerhost) || fail "no docker daemon reachable (DOCKER_HOST, local docker, socket file)"
  echo "$DH"
fi

if [ $FAKE = 0 ] && [ -z "$BASE_URL" ]; then
  HAVE=0; for k in ANTHROPIC_API_KEY OPENAI_API_KEY GEMINI_API_KEY GROK_API_KEY QWEN_API_KEY; do [ -n "${!k:-}" ] && HAVE=1; done
  [ $HAVE = 1 ] || fail "no API key in the environment; use --fake for a run without a model"
fi

[ -n "$RUN_ID" ] || RUN_ID=$(date +%Y%m%d-%H%M%S)$([ $FAKE = 1 ] && echo -fake)
DATA="$ROOT/eval/results/swe/_data/${DATASET//\//_}-$RUN_ID.jsonl"

step instances
F=(--dataset "$DATASET" --out "$DATA")
for i in "${IDS[@]+"${IDS[@]}"}"; do F+=(--id "$i"); done
[ -n "$LIMIT" ] && F+=(--limit "$LIMIT")
uv run python -m jllm_swe.fetch "${F[@]}"

step "agent run $RUN_ID"
A=(--instances "$DATA" --max-turns "$MAX_TURNS" --timeout "$TIMEOUT" --run-id "$RUN_ID")
[ $FAKE = 1 ] && A+=(--fake)
[ -n "$PROVIDER" ] && A+=(--provider "$PROVIDER")
[ -n "$MODEL" ] && A+=(--model "$MODEL")
[ -n "$BASE_URL" ] && A+=(--base-url "$BASE_URL")
[ -n "$MAX_TASK" ] && A+=(--max-task-cost "$MAX_TASK")
[ -n "$MAX_RUN" ] && A+=(--max-run-cost "$MAX_RUN")
uv run jllm-swe "${A[@]}"
RUN_DIR="$ROOT/eval/results/swe/$RUN_ID"

if [ $NOSCORE = 1 ] || [ $FAKE = 1 ]; then echo "Not scored. Results: $RUN_DIR"; exit 0; fi
step "scoring (official harness)"
uv run python -m jllm_swe.score "$RUN_DIR" --dataset "$DATASET"
echo "Done. Report: $RUN_DIR  (summary.md = run, *.json = official score)"
