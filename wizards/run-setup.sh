#!/usr/bin/env bash
# Starts the guided setup (jllm-setup) from the source checkout: a local browser wizard that writes the jllm configuration.
#   wizards/run-setup.sh                               # builds the setup when missing or older than its sources
#   wizards/run-setup.sh --rebuild                     # build first in any case
#   wizards/run-setup.sh --no-browser --draft-dir DIR
# Needs java 21+ (JAVA_HOME, else the java on the PATH) and Maven for the build.
set -euo pipefail
MODULE="$(cd "$(dirname "$0")/jllm-setup" && pwd)"
REPO="$(cd "$MODULE/../.." && pwd)"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"

find_jar() {
  ls -t "$MODULE"/target/jllm-setup-*.jar 2>/dev/null | grep -v -- '-shaded\.jar$' | head -1 || true
}

version="$("$JAVA" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')"
if [[ -z "$version" || "${version%%.*}" -lt 21 ]]; then
  echo "ERROR: java 21+ needed (found '${version:-none}'); set JAVA_HOME" >&2
  exit 1
fi

rebuild=0
rest=()
for a in "$@"; do
  if [[ "$a" == "--rebuild" ]]; then rebuild=1; else rest+=("$a"); fi
done
jar="$(find_jar)"
if [[ -z "$jar" ]] || [[ -n "$(find "$MODULE/src/main" "$MODULE/pom.xml" -type f -newer "$jar" -print -quit)" ]]; then
  rebuild=1
fi
if (( rebuild )); then
  command -v mvn >/dev/null || { echo "ERROR: mvn not found in PATH" >&2; exit 1; }
  echo "Building the setup..."
  (cd "$REPO" && mvn -q -B -pl wizards/jllm-setup -am package -DskipTests)
  jar="$(find_jar)"
fi
exec "$JAVA" -jar "$jar" ${rest[@]+"${rest[@]}"}
