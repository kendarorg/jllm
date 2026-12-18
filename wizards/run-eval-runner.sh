#!/usr/bin/env bash
# Starts the jllm eval runner: a local web page to run jllm-eval, harness-bench and the SWE-bench runners and read
# their results.
#   wizards/run-eval-runner.sh                       # builds the runner when missing or older than its sources
#   wizards/run-eval-runner.sh --rebuild             # build first in any case
#   wizards/run-eval-runner.sh --port 8765 --no-browser
# Needs java 21+ (JAVA_HOME, else the java on the PATH) and Maven for the build.
set -euo pipefail
MODULE="$(cd "$(dirname "$0")/jllm-eval-runner" && pwd)"
REPO="$(cd "$MODULE/../.." && pwd)"
JAR="$MODULE/target/jllm-eval-runner.jar"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"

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
if [[ ! -f "$JAR" ]] || [[ -n "$(find "$MODULE/src/main" "$MODULE/pom.xml" -type f -newer "$JAR" -print -quit)" ]]; then
  rebuild=1
fi
if (( rebuild )); then
  command -v mvn >/dev/null || { echo "ERROR: mvn not found in PATH" >&2; exit 1; }
  echo "Building the eval runner..."
  (cd "$REPO" && mvn -q -B -Peval -pl wizards/jllm-eval-runner -am package -DskipTests)
fi
exec "$JAVA" -jar "$JAR" --repo "$REPO" ${rest[@]+"${rest[@]}"}
