#!/usr/bin/env sh
# Feasibility spike of the container runner (go/no-go): image size, cold start, CPU benchmark, per-call latency.
# Needs a Docker daemon and python3 on the machine that runs it (Linux, macOS, or Windows with Docker Desktop and a POSIX
# shell). Usage: docker/sandbox/jsrunner/spike.sh [--no-build]
# Env: IMAGE (default jllm-sandbox:spike), COLD_RUNS (20), CPU_RUNS (5), CALLS (300), PLATFORM (optional, e.g. linux/arm64)
# Results go to stdout and to spike-results.txt in the current directory; copy the figures into SPIKE.md.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
image="${IMAGE:-jllm-sandbox:spike}"
container="jllm-jsrunner-spike-$$"
out="spike-results.txt"
py="$(command -v python3 || command -v python || true)"
[ -n "$py" ] || { echo "python3 is needed for the measurement client" >&2; exit 2; }
platform=""
[ -n "${PLATFORM:-}" ] && platform="--platform $PLATFORM"

log() { echo "$@" | tee -a "$out"; }
: > "$out"
log "# jsrunner spike $(date -u +%Y-%m-%dT%H:%M:%SZ) host: $(uname -sm), $(docker version --format '{{.Server.Os}}/{{.Server.Arch}} docker {{.Server.Version}}')"

if [ "${1:-}" != "--no-build" ]; then
  start=$(date +%s)
  # shellcheck disable=SC2086
  docker build $platform -t "$image" "$root/docker/sandbox"
  log "build seconds: $(( $(date +%s) - start ))"
fi

log "image size bytes: $(docker image inspect --format '{{.Size}}' "$image")"
log "runner binary bytes: $(docker run --rm --entrypoint stat "$image" -c %s /opt/jllm/jsrunner/runner)"
log "base size bytes (python:3.12-slim pin of the Dockerfile): $(docker image inspect --format '{{.Size}}' "$(sed -n 's/^FROM \(python:[^ ]*\).*/\1/p' "$root/docker/sandbox/Dockerfile" | head -1)" 2>/dev/null || echo unknown)"

cleanup() { docker rm -f "$container" >/dev/null 2>&1 || true; }
trap cleanup EXIT INT TERM
# the flags of ContainerRegistry: read-only root, tmpfs /tmp, no capabilities, network none, agent user 1000:1000
# shellcheck disable=SC2086
docker run -d --name "$container" $platform --network none --read-only --tmpfs /tmp:rw,size=64m --cap-drop ALL \
  --security-opt no-new-privileges --memory 512m --cpus 1.0 --pids-limit 256 --user 1000:1000 -e HOME=/tmp \
  "$image" sleep 3600 >/dev/null

log "--- cold start (return 1), runs: ${COLD_RUNS:-20}"
"$py" "$here/spike_client.py" "$container" cold "${COLD_RUNS:-20}" | tee -a "$out"
log "--- cpu benchmark (bench.js), runs: ${CPU_RUNS:-5}; run the same body in the in-process engine and compare"
"$py" "$here/spike_client.py" "$container" cpu "${CPU_RUNS:-5}" | tee -a "$out"
log "--- per-call latency over docker exec -i, calls: ${CALLS:-300}"
"$py" "$here/spike_client.py" "$container" latency "${CALLS:-300}" | tee -a "$out"
log "done; results in $out"
