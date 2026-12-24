#!/usr/bin/env bash
# Runs the built web app (jllm-web/target) with the GraalJS set of .downloaded-libs/graal/<graalvm.version>/repo on the loader path.
# Needs dev/setup.sh first, then mvn -DskipTests package.
# Usage: dev/run-web.sh [config] [web arguments]. config is a folder of configs/: webSafe (default) or unsafe
# (development and testing only).
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
cfg=webSafe
case ${1:-} in -*|"") ;; *) cfg=$1; shift;; esac
cdir="$root/configs/$cfg"
[ -d "$cdir/webauth" ] || { echo "unknown configuration '$cfg' (see configs/: webSafe, unsafe)" >&2; exit 1; }
gver=$(sed -n 's:.*<graalvm.version>\(.*\)</graalvm.version>.*:\1:p' "$root/pom.xml" | head -1)
dir="$root/.downloaded-libs/graal/$gver"
[ -d "$dir/repo" ] || { echo "GraalJS $gver is not set up: run dev/setup.sh" >&2; exit 1; }
version=$(sed -n 's:.*<revision>\(.*\)</revision>.*:\1:p' "$root/pom.xml" | head -1)
jar="$root/jllm-web/target/jllm-web-$version.jar"
[ -f "$jar" ] || { echo "missing $jar: run mvn -DskipTests package" >&2; exit 1; }
win=0; case "$(uname -s)" in MINGW*|MSYS*|CYGWIN*) win=1;; esac
p() { if [ "$win" = 1 ]; then cygpath -w "$1"; else printf '%s' "$1"; fi; }
loader=""
while IFS= read -r j; do loader="${loader:+$loader,}$(p "$j")"; done < <(find "$dir/repo" -name '*.jar' | sort)
mkdir -p "$cdir/tmp"
# the server writes into webauth and config (passwords, stored settings): it runs on a copy, made once, not on the tracked files
for d in webauth config; do
  if [ -d "$cdir/$d" ] && [ ! -d "$cdir/tmp/$d" ]; then
    rm -rf "$cdir/tmp/$d.part"
    cp -R "$cdir/$d" "$cdir/tmp/$d.part"
    mv "$cdir/tmp/$d.part" "$cdir/tmp/$d"
  fi
done
opts=("--jllm.webauth-dir=$(p "$cdir/tmp/webauth")" "--jllm.chats-dir=$(p "$cdir/tmp/chats")")
[ -f "$cdir/application.properties" ] && opts+=("--spring.config.additional-location=file:$(p "$cdir")/")
[ -d "$cdir/tmp/config" ] && opts+=("--jllm.config-dir=$(p "$cdir/tmp/config")")
[ -d "$cdir/flows" ] && opts+=("--jllm.flows-seed-dir=$(p "$cdir/flows")")
[ -d "$root/target/plugins" ] && opts+=("--jllm.plugin-dir=$(p "$root/target/plugins")")
if [ "$cfg" = unsafe ]; then
  echo "WARNING: unsafe configuration: local shell with full host access, default passwords. Development and testing only." >&2
fi
echo "GraalJS $gver from $(p "$dir"), configuration $cfg" >&2
if [ "$cfg" = webSafe ] && [ -z "${JLLM_TOKEN_KEY:-}" ] && [ -t 0 ]; then
  key=$(head -c 32 /dev/urandom | base64)
  cat >&2 <<NOTE

NOTE: JLLM_TOKEN_KEY is not set. webSafe needs it to encrypt the stored OAuth tokens and does not start without it.
A new key was generated for this run only. To keep it, add this line to your shell profile:

  export JLLM_TOKEN_KEY='$key'

Without the same key at the next start, the tokens stored in this run cannot be read.
The administrator password is written once to the startup log ("Generated password for administrator"): copy it.

NOTE
  printf 'Press Enter to start with this key, Ctrl+C to stop: ' >&2
  read -r _ || exit 1
  export JLLM_TOKEN_KEY="$key"
fi
cd "$cdir/tmp"
exec java "-Dloader.path=$loader" "-Djllm.graal.dir=$(p "$dir")" -jar "$(p "$jar")" "${opts[@]}" "$@"
