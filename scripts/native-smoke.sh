#!/bin/sh
# Smoke test for the native piji binary: runs it without a real model (faux provider) and checks the output.
# Covers what JVM tests cannot: the version resource, Jackson and the session file under native-image.
# Usage: scripts/native-smoke.sh [path/to/piji]
set -eu

bin=${1:-piji-cli/build/native/nativeCompile/piji}
[ -x "$bin" ] || { echo "No executable at $bin; run ./gradlew :piji-cli:nativeCompile first" >&2; exit 1; }
bin=$(cd "$(dirname "$bin")" && pwd)/$(basename "$bin")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work/home" "$work/project"
cd "$work/project"

fail() {
    echo "FAIL: $1" >&2
    exit 1
}

run() {
    FAUX_API_KEY=x "$bin" "-Duser.home=$work/home" "$@" </dev/null
}

version=$(run --version)
echo "$version" | grep -Eq '^piji [0-9]+\.[0-9]+\.[0-9]+(-SNAPSHOT)?$' || fail "--version printed '$version'"

reply=$(run -p --model faux/echo "hi")
[ "$reply" = "hi" ] || fail "-p printed '$reply'"

# The session written above must read back: -c restores the model from it, so no --model here.
again=$(run -p -c "again")
[ "$again" = "again" ] || fail "-p -c printed '$again'"

events=$(run --mode json --no-session --model faux/echo "hi")
echo "$events" | head -n 1 | grep -q '"type":"session"' || fail "--mode json did not start with the session header"
echo "$events" | grep -q '"type":"agent_end"' || fail "--mode json has no agent_end event"

echo "native smoke test passed: $version"
