#!/usr/bin/env sh
# Builds the sandbox image for a remote Docker host (the default image plus openssl) and optionally pushes it.
# Usage: scripts/tools/build-sandbox-image.sh [IMAGE[:TAG]] [--push]
# Then set sandbox.docker.image=IMAGE (it must be reachable from the Docker host: push it, or build it there).
set -eu
image="jllm-sandbox"
push=0
for a in "$@"; do
  case "$a" in
    --push) push=1 ;;
    *) image="$a" ;;
  esac
done
root="$(cd "$(dirname "$0")/../.." && pwd)"
docker build -t "$image" "$root/docker/sandbox"
docker run --rm --entrypoint sh "$image" -c "python --version && command -v openssl && command -v sh"
if [ "$push" = 1 ]; then docker push "$image"; fi
echo "Built $image. Set sandbox.docker.image=$image"
