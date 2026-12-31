#!/bin/sh
# Smoke test for the native piji binary: runs it without a real model (faux provider) and checks the output.
# Covers what JVM tests cannot: the version resource, Jackson and the session file under native-image.
# Usage: scripts/native-smoke.sh [path/to/piji]
set -eu

bin=${1:-piji-cli/build/native/nativeCompile/piji}
[ -x "$bin" ] || { echo "No executable at $bin; run ./gradlew :piji-cli:nativeCompile first" >&2; exit 1; }
bin=$(cd "$(dirname "$bin")" && pwd)/$(basename "$bin")
root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
server=
trap 'if [ -n "$server" ]; then kill "$server"; wait "$server" 2>/dev/null || true; fi; rm -rf "$work"' EXIT
mkdir "$work/home" "$work/project"
cd "$work/project"

fail() {
    echo "FAIL: $1" >&2
    exit 1
}

# Every run is stopped after a minute, so a hang fails the test instead of blocking it.
limit() {
    perl -e 'alarm 60; exec @ARGV or die "cannot run $ARGV[0]: $!\n"' "$@"
}

run() {
    FAUX_API_KEY=x SMOKE_ANTHROPIC_API_KEY=x SMOKE_COMPLETIONS_API_KEY=x SMOKE_RESPONSES_API_KEY=x \
        SMOKE_GOOGLE_API_KEY=x \
        limit "$bin" "-Duser.home=$work/home" "$@" </dev/null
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

# RPC: commands on stdin; closing stdin waits for the run to finish.
rpc=$(printf '%s\n' '{"id":"1","type":"prompt","message":"hi"}' '{"id":"2","type":"get_state"}' \
    '{"id":"3","type":"bash","command":"echo native"}' |
    FAUX_API_KEY=x limit "$bin" "-Duser.home=$work/home" --mode rpc --no-session --model faux/echo)
printf '%s\n' "$rpc" | grep -q '"id":"1","type":"response","command":"prompt","success":true' ||
    fail "--mode rpc did not accept the prompt: '$rpc'"
printf '%s\n' "$rpc" | grep -q '"command":"get_state","success":true' || fail "--mode rpc did not answer get_state: '$rpc'"
printf '%s\n' "$rpc" | grep -q '"type":"agent_end"' || fail "--mode rpc has no agent_end event"
printf '%s\n' "$rpc" | grep -q '"id":"3","type":"response","command":"bash","success":true,"data":{"output":"native\\n","exitCode":0' ||
    fail "--mode rpc did not run bash: '$rpc'"

# Skills: frontmatter goes through snakeyaml-engine, and the skill lands in the system prompt in the session file.
mkdir -p .piji/skills/demo "$work/home/.piji/skills/broken"
printf -- '---\nname: demo\ndescription: >\n  A demo skill,\n  folded.\nmetadata:\n  author: smoke\n---\nBody.\n' \
    >.piji/skills/demo/SKILL.md
printf -- '---\ndescription: [oops\n---\n' >"$work/home/.piji/skills/broken/SKILL.md"
warnings=$(run -p --model faux/echo "skills" 2>&1 >/dev/null)
echo "$warnings" | grep -q "broken/SKILL.md: .* at line 1" || fail "no warning for the broken skill: '$warnings'"
echo "$warnings" | grep -q "demo" && fail "warning for the valid skill: '$warnings'"
grep -rq '<name>demo</name>' "$work/home/.piji/sessions" || fail "the demo skill is not in the system prompt"
grep -rq 'A demo skill, folded.' "$work/home/.piji/sessions" || fail "the folded description was not parsed"
skill=$(run -p --model faux/echo "/skill:demo go" 2>/dev/null)
echo "$skill" | grep -q '^<skill name="demo"' || fail "/skill:demo was not expanded: '$skill'"
echo "$skill" | grep -q '^go$' || fail "/skill:demo lost its request: '$skill'"

# Prompts: /name expands with shell-like arguments.
mkdir -p .piji/prompts
printf -- '---\nargument-hint: "[focus]"\n---\nReview. Focus: ${1:-bugs}, then $2.\n' >.piji/prompts/review.md
expanded=$(run -p --model faux/echo '/review "error handling" tests' 2>/dev/null)
[ "$expanded" = "Review. Focus: error handling, then tests." ] || fail "/review printed '$expanded'"

# Extensions: a native image cannot load jars, so it skips them with a warning and still runs.
mkdir -p .piji/extensions
printf 'not really a jar' >.piji/extensions/demo.jar
skipped=$(run -p --model faux/echo "ext" 2>&1 >/dev/null)
echo "$skipped" | grep -q "1 extension jar(s) skipped: jar extensions need the JVM distribution" ||
    fail "no warning for the skipped extension jar: '$skipped'"
rm -r .piji/extensions

# Process extensions do run in a native image: the Python example answers /todos.
if command -v python3 >/dev/null 2>&1; then
    printf '{"extensions": [{"command": ["python3", "%s"]}]}\n' "$root/examples/process-extension/todo.py" \
        >.piji/settings.json
    todos=$(run -p --model faux/echo "/todos" 2>&1 >/dev/null)
    echo "$todos" | grep -q "No todos." || fail "the Python extension did not answer /todos: '$todos'"
    rm .piji/settings.json

    # The model SDKs find their types by reflection, so a type missing from the image's config fails only here.
    # Each API gets a round with thinking and a tool call, and a request that the server refuses.
    python3 "$root/scripts/fake-model-server.py" "$root/piji-ai/src/test/resources/fixtures" "$work/requests.log" \
        >"$work/port" &
    server=$!
    tries=0
    until [ -s "$work/port" ]; do
        tries=$((tries + 1))
        [ "$tries" -le 50 ] || fail "the fake model server did not start"
        sleep 0.2
    done
    base="http://127.0.0.1:$(cat "$work/port")"
    model='"reasoning":true,"input":["text"],"contextWindow":200000,"maxTokens":32000'
    cat >"$work/home/.piji/models.json" <<EOF
{"providers": {
  "smoke-anthropic": {"baseUrl": "$base", "api": "anthropic-messages", "models": [{"id": "m", $model}]},
  "smoke-completions": {"baseUrl": "$base/v1", "api": "openai-completions", "models": [{"id": "m", $model}]},
  "smoke-responses": {"baseUrl": "$base/v1", "api": "openai-responses", "models": [{"id": "m", $model}]},
  "smoke-google": {"baseUrl": "$base/v1beta", "api": "google-generative-ai", "models": [{"id": "m", $model}]}
}}
EOF
    for api in anthropic completions responses google; do
        reply=$(run -p --no-session --thinking high --model "smoke-$api/m" "hi" 2>"$work/err") || true
        [ "$reply" = "Tool ran." ] || fail "the $api API printed '$reply': $(cat "$work/err")"
        refused=$(run -p --no-session --model "smoke-$api/m" "please fail" 2>&1) || true
        echo "$refused" | grep -q "400.*bad" || fail "the $api API did not show the server's error: '$refused'"
    done
else
    echo "python3 not found: skipping the process extension and model API checks" >&2
fi

echo "native smoke test passed: $version"
