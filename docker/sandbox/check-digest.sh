#!/usr/bin/env sh
# Digest checks for the sandbox image.
#   check-digest.sh pins [DOCKERFILE]      every FROM of the Dockerfile is pinned by @sha256 (build stages excepted)
#   check-digest.sh deployed IMAGE         the image IMAGE on the Docker host (DOCKER_HOST honoured) has the digest pinned
#                                          in docker/sandbox/IMAGE_DIGEST; IMAGE must be a pulled/published reference
#   check-digest.sh deployed IMAGE DIGEST  same, against an explicit sha256:... digest
# Exit 0 equal, 1 different or unpinned, 2 usage or missing data.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
mode="${1:-}"
case "$mode" in
  pins)
    file="${2:-$here/Dockerfile}"
    bad=0
    stages=""
    while IFS= read -r line; do
      case "$line" in
        [Ff][Rr][Oo][Mm]\ *)
          # FROM [--platform=x] image [AS name]
          set -- $line
          shift
          while [ $# -gt 0 ] && [ "${1#--}" != "$1" ]; do shift; done
          image="$1"
          name=""
          if [ $# -ge 3 ]; then name="$3"; fi
          case " $stages " in *" $image "*) image="" ;; esac
          # a stage chosen by a build argument (FROM jsrunner-${JSRUNNER}): its fixed prefix names earlier stages
          case "$image" in
            *'${'*) case " $stages " in *" ${image%%\$\{*}"*) image="" ;; esac ;;
          esac
          if [ -n "$image" ] && [ "$image" != "scratch" ]; then
            case "$image" in
              *@sha256:????????????????????????????????????????????????????????????????) ;;
              *) echo "not pinned by digest: $image" >&2; bad=1 ;;
            esac
          fi
          if [ -n "$name" ]; then stages="$stages $name"; fi
          ;;
      esac
    done < "$file"
    [ "$bad" = 0 ] && echo "all base images are pinned by digest"
    exit "$bad"
    ;;
  deployed)
    image="${2:-}"
    [ -n "$image" ] || { echo "usage: $0 deployed IMAGE [sha256:DIGEST]" >&2; exit 2; }
    expected="${3:-}"
    if [ -z "$expected" ]; then
      [ -f "$here/IMAGE_DIGEST" ] || { echo "no $here/IMAGE_DIGEST" >&2; exit 2; }
      expected="$(grep -E '^sha256:[0-9a-f]{64}$' "$here/IMAGE_DIGEST" | head -1 || true)"
      [ -n "$expected" ] || { echo "IMAGE_DIGEST holds no sha256:<64 hex> line: publish the image and record its digest" >&2; exit 2; }
    fi
    # the digest the host resolved for the reference (repo digest), not the local image id
    actual="$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$image" | sed -n 's/.*@\(sha256:[0-9a-f]\{64\}\)$/\1/p' | grep -Fx "$expected" || true)"
    if [ "$actual" = "$expected" ]; then
      echo "deployed image $image has the pinned digest $expected"
      exit 0
    fi
    echo "digest mismatch for $image: pinned $expected, host has:" >&2
    docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$image" >&2 || true
    exit 1
    ;;
  *)
    echo "usage: $0 pins [Dockerfile] | deployed IMAGE [sha256:DIGEST]" >&2
    exit 2
    ;;
esac
