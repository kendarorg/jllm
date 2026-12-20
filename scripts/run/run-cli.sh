#!/usr/bin/env bash
# Runs the built CLI (jllm-cli/target) with the GraalJS set of .downloaded-libs/graal/<graalvm.version>/repo on the class path.
# Needs scripts/setup/setup.sh first, then mvn -DskipTests package.
# Usage: scripts/run/run-cli.sh [config] [cli arguments]. config is a folder of samples/runConfigs/: cliSafe (default) or unsafe
# (development and testing only). The current directory is the project the agent works on.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
cfg=cliSafe
case ${1:-} in -*|"") ;; *) cfg=$1; shift;; esac
settings="$root/samples/runConfigs/$cfg/settings.json"
[ -f "$settings" ] || { echo "unknown configuration '$cfg' (see samples/runConfigs/: cliSafe, unsafe)" >&2; exit 1; }
gver=$(sed -n 's:.*<graalvm.version>\(.*\)</graalvm.version>.*:\1:p' "$root/pom.xml" | head -1)
dir="$root/.downloaded-libs/graal/$gver"
[ -d "$dir/repo" ] || { echo "GraalJS $gver is not set up: run scripts/setup/setup.sh" >&2; exit 1; }
version=$(sed -n 's:.*<revision>\(.*\)</revision>.*:\1:p' "$root/pom.xml" | head -1)
jar="$root/jllm-cli/target/jllm-cli-$version.jar"
[ -f "$jar" ] || { echo "missing $jar: run mvn -DskipTests package" >&2; exit 1; }
sep=:; win=0; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) win=1; sep=";";; esac
cp="$jar"
while IFS= read -r j; do cp="$cp$sep$j"; done < <(find "$dir/repo" -name '*.jar' | sort)
if [ "$win" = 1 ]; then cp=$(cygpath -wp "$cp" 2>/dev/null || echo "$cp"); dir=$(cygpath -w "$dir"); settings=$(cygpath -w "$settings"); fi
opts=(--settings "$settings")
[ "$cfg" = cliSafe ] && opts+=(--mode default --sandbox docker)
[ -d "$root/target/plugins" ] && opts+=(--plugin-dir "$root/target/plugins")
[ "$cfg" = unsafe ] && echo "WARNING: unsafe configuration: no sandbox, the model can read, change or destroy anything you can. Development and testing only." >&2
echo "GraalJS $gver from $dir, configuration $cfg" >&2
exec java "-Djllm.graal.dir=$dir" -cp "$cp" org.kendar.llm.cli.Main "${opts[@]}" "$@"
