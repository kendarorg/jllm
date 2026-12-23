#!/usr/bin/env bash
# One agent turn, exit code forwarded (harness-bench OCI contract). The container is the sandbox.
set -euo pipefail
: "${HARNESSBENCH_PROMPT:?}" "${HARNESSBENCH_CONFIG:?}" "${HARNESSBENCH_STATE:?}" "${HARNESSBENCH_TRACE:?}"
export HOME="${HARNESSBENCH_STATE}/home"
mkdir -p "$HOME" "${HARNESSBENCH_TRACE}"
# model, turns, timeout and endpoint come from the rendered config (runner writes them)
cfg() { python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])' "$HARNESSBENCH_CONFIG" "$1"; }
set +e
java "-Xmx$(cfg xmx)" "-Djllm.home=${HARNESSBENCH_STATE}/jllm" -jar /opt/jllm/jllm-cli.jar \
  --mode auto --sandbox none --workdir /workspace --settings /opt/jllm/settings.json \
  --max-turns "$(cfg max_turns)" --timeout "$(cfg timeout)" \
  --json-result "${HARNESSBENCH_TRACE}/jllm-result.json" \
  --prompt "$(<"${HARNESSBENCH_PROMPT}")" \
  > >(tee "${HARNESSBENCH_TRACE}/events.jsonl") 2> >(tee "${HARNESSBENCH_TRACE}/stderr.log" >&2)
status=$?
set -e
chmod -R a+rX /workspace "${HARNESSBENCH_TRACE}" 2>/dev/null || true
exit "$status"
