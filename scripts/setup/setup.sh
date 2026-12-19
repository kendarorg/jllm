#!/usr/bin/env bash
# One-time setup: downloads the GraalJS libraries into .downloaded-libs/graal/<graalvm.version>/ (git-ignored) and runs the first build.
# Usage: scripts/setup/setup.sh [--edition community] [--accept-license] [--no-build] [--sql mysql|postgres|all|none]
# - --sql: also downloads the JDBC drivers of the SQL store into .downloaded-libs/<db>/<version>/ (default all; SQLite is
#   bundled): scripts/setup/fetch-sql-driver.sh. MySQL is GPL with the FOSS exception: asked y/N unless --accept-license
# - the version is graalvm.version of the root pom; run this again after it changes
# - default edition: commercial (Oracle GraalVM Free Terms and Conditions, asked y/N before any download).
#   --edition community needs no terms (weaker isolation: no hard memory separation)
# - --accept-license accepts the commercial terms silently; without it and without a terminal the script fails
# - --no-build skips "mvn -DskipTests install"
# The GraalJS libraries are not in the repository: when .downloaded-libs/graal/ holds them you downloaded them here and accepted the
# terms of the chosen edition.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
edition=oracle; accept=0; build=1; sql=all
while [ $# -gt 0 ]; do
  case $1 in
    --edition) [ $# -ge 2 ] || { echo "--edition needs a value" >&2; exit 2; }
      case $2 in community) edition=community;; commercial|oracle) edition=oracle;; *) echo "edition is community or commercial" >&2; exit 2;; esac; shift;;
    --accept-license) accept=1;;
    --no-build) build=0;;
    --sql) case ${2:-} in mysql|postgres|all|none) sql=$2;; *) echo "--sql is mysql, postgres, all or none" >&2; exit 2;; esac; shift;;
    *) echo "unknown argument $1" >&2; exit 2;;
  esac
  shift
done
version=$(sed -n 's:.*<graalvm.version>\(.*\)</graalvm.version>.*:\1:p' "$root/pom.xml" | head -1)
[ -n "$version" ] || { echo "graalvm.version not found in $root/pom.xml" >&2; exit 1; }
if [ "$edition" = oracle ] && [ "$accept" = 0 ]; then
  echo "GraalJS $version (Oracle GraalVM) is under the Oracle GraalVM Free Terms and Conditions:"
  echo "  https://www.oracle.com/downloads/licenses/graal-free-license.html"
  if [ -t 0 ]; then
    read -r -p "Do you accept these terms? [y/N] " answer
  elif [ -r /dev/tty ] && { : < /dev/tty; } 2>/dev/null; then
    read -r -p "Do you accept these terms? [y/N] " answer < /dev/tty
  else
    echo "no terminal to ask on: read the terms and run again with --accept-license" >&2; exit 1
  fi
  case $answer in y|Y|yes|YES|Yes) ;; *) echo "terms not accepted: nothing downloaded" >&2; exit 1;; esac
fi
graal="$root/.downloaded-libs/graal"; target="$graal/$version"
mkdir -p "$target"
sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
# true when $target already holds the set of this edition: manifest, gate pom and every listed jar with its SHA-256
graal_present() {
  local manifest="$target/graaljs-$edition.manifest" sum path n=0
  [ -f "$manifest" ] && [ -f "$target/repo/org/kendar/llm/graal/jllm-graal-set/$version/jllm-graal-set-$version.pom" ] || return 1
  while read -r sum path; do
    sum=$(printf '%s' "$sum" | tr -d '\r'); path=$(printf '%s' "$path" | tr -d '\r')
    [[ $sum =~ ^[0-9a-f]{64}$ ]] || continue
    [ -f "$target/repo/$path" ] && [ "$(sha256 "$target/repo/$path")" = "$sum" ] || return 1
    n=$((n + 1))
  done < "$manifest"
  [ "$n" -gt 0 ]
}
if graal_present; then
  echo "GraalJS $edition $version already in $target/repo (SHA-256 checked): not downloaded again"
else
  "$root/scripts/release/graaljs/resolve.sh" "$edition" "$target" --accept-terms --repo "$target/repo"
fi
# Maven caches a "not found" for the gate artifact (a restored ~/.m2, or a build run before this setup) and does not
# retry until the update interval has elapsed: drop it so the repo just filled is read
rm -rf "${HOME}/.m2/repository/org/kendar/llm/graal"
# other versions (and the old .downloaded-libs/graal/<version>/<edition> layout) are obsolete
for d in "$graal"/*/; do
  [ -d "$d" ] || continue
  [ "$(basename "$d")" = "$version" ] || { echo "removing old $d"; rm -rf "$d"; }
done
for d in "$target"/*/; do
  [ -d "$d" ] || continue
  [ "$(basename "$d")" = repo ] || { echo "removing old $d"; rm -rf "$d"; }
done
if [ "$sql" != none ]; then
  args=("$sql"); [ "$accept" = 0 ] || args+=(--accept-license)
  "$root/scripts/setup/fetch-sql-driver.sh" "${args[@]}"
fi
if [ "$build" = 1 ]; then
  cd "$root"
  mvn -DskipTests install
fi
