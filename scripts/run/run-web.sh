#!/usr/bin/env bash
# Runs the built web app (jllm-web/target) with the GraalJS set of .downloaded-libs/graal/<graalvm.version>/repo on the loader path.
# Needs scripts/setup/setup.sh first, then mvn -DskipTests package.
# Usage: scripts/run/run-web.sh [config] [web arguments]. config is a folder of samples/runConfigs/: webSafe (default) or unsafe
# (development and testing only).
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cfg=webSafe
case ${1:-} in -*|"") ;; *) cfg=$1; shift;; esac
cdir="$root/samples/runConfigs/$cfg"
[ -d "$cdir/webauth" ] || { echo "unknown configuration '$cfg' (see samples/runConfigs/: webSafe, unsafe)" >&2; exit 1; }
gver=$(sed -n 's:.*<graalvm.version>\(.*\)</graalvm.version>.*:\1:p' "$root/pom.xml" | head -1)
dir="$root/.downloaded-libs/graal/$gver"
[ -d "$dir/repo" ] || { echo "GraalJS $gver is not set up: run scripts/setup/setup.sh" >&2; exit 1; }
version=$(sed -n 's:.*<revision>\(.*\)</revision>.*:\1:p' "$root/pom.xml" | head -1)
jar="$root/jllm-web/target/jllm-web-$version.jar"
[ -f "$jar" ] || { echo "missing $jar: run mvn -DskipTests package" >&2; exit 1; }
win=0; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) win=1;; esac
p() { if [ "$win" = 1 ]; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
loader=""
while IFS= read -r j; do loader="${loader:+$loader,}$(p "$j")"; done < <(find "$dir/repo" -name '*.jar' | sort)
mkdir -p "$cdir/tmp"
opts=("--jllm.webauth-dir=$(p "$cdir/webauth")" "--jllm.chats-dir=$(p "$cdir/tmp/chats")")
[ -f "$cdir/application.properties" ] && opts+=("--spring.config.additional-location=file:$(p "$cdir")/")
[ -d "$cdir/config" ] && opts+=("--jllm.config-dir=$(p "$cdir/config")")
[ -d "$cdir/flows" ] && opts+=("--jllm.flows-seed-dir=$(p "$cdir/flows")")
[ -d "$root/target/plugins" ] && opts+=("--jllm.plugin-dir=$(p "$root/target/plugins")")
if [ "$cfg" = unsafe ]; then
  echo "WARNING: unsafe configuration: local shell with full host access, default passwords. Development and testing only." >&2
fi
echo "GraalJS $gver from $(p "$dir"), configuration $cfg" >&2
cd "$cdir/tmp"
exec java "-Dloader.path=$loader" "-Djllm.graal.dir=$(p "$dir")" -jar "$(p "$jar")" "${opts[@]}" "$@"
