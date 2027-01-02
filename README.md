# piji

A coding agent for the terminal, and the Java libraries it is built from.

piji follows the design of [Pi](https://github.com/earendil-works/pi): a small, readable agent loop, four core
tools (`read`, `write`, `edit`, `bash`), sessions saved as a tree you can branch and resume, and a streaming LLM
API with several providers. It is written in Java 21 with few dependencies and ships as a single native binary
built with GraalVM.

> **Status:** early. The interactive, print, JSON and RPC modes, sessions, context compaction, skills, prompts,
> extensions and the native build work, with Anthropic, OpenAI, Google Gemini and OpenAI-compatible providers.
> Expect breaking changes before 1.0.

## Install

### The CLI

With Homebrew (macOS arm64, Linux x64 and arm64):

```sh
brew install goodspb/tap/piji
```

Or download a binary from [Releases](https://github.com/goodspb/piji/releases). Each release also has
`piji-<version>-jvm.zip`, which runs anywhere with Java 21 or newer: unzip it and run `bin/piji`.

### The libraries

The [libraries](#libraries) are on Maven Central under the group `com.goodspb`. They need Java 21 or newer.
Each module brings the ones below it, so an agent needs only `piji-agent`:

```kotlin
dependencies {
    implementation("com.goodspb:piji-agent:0.3.0")
}
```

Use `piji-session` (from 0.4.0) to keep conversations in your own database, `piji-coding-agent` for the coding
tools, or `piji-ai` for the LLM API alone.

## Set up a model

piji reads API keys from environment variables named after the provider:

```sh
export ANTHROPIC_API_KEY=...   # or OPENAI_API_KEY, GEMINI_API_KEY, DEEPSEEK_API_KEY, ...
```

You can also store keys in `~/.piji/auth.json`:

```json
{ "anthropic": { "type": "api_key", "key": "sk-..." } }
```

or pass one with `--api-key`. `piji --list-models` shows the models you can use; pick one with
`--model provider/id`.

## Use

```sh
piji                        # interactive mode in the current directory
piji -p "fix the failing test"            # run once and print the answer
piji -p --mode json "list the files"      # one JSON event per line
piji --mode rpc             # JSON commands on stdin, events on stdout
piji -c                     # continue the most recent session here
piji -r                     # pick a session to resume
```

In interactive mode, type `/help` for the commands (`/model`, `/tree`, `/fork`, `/resume`, `/new`, `/session`,
`/compact`, `/copy`, `/thinking`) and keys. `!command` runs a shell command and adds its output to the
conversation, so the model sees it with your next message; `!!command` runs one without adding it. piji adds `AGENTS.md`
(or `CLAUDE.md`) to the system prompt, from `~/.piji` and from each directory between the filesystem root and the
working directory. Sessions are saved under `~/.piji/sessions/`.

Skills follow the [Agent Skills](https://agentskills.io) standard: put a `SKILL.md` with a `name` and a
`description` in its frontmatter under `~/.piji/skills/<name>/` or `.piji/skills/<name>/`. piji lists each skill's
name, description and path in the system prompt, and the model reads the file when a task matches. Type
`/skill:<name> [request]` to run one explicitly. `--skill <path>` loads more; `--no-skills` skips the default
directories.

Prompts are reusable messages: `~/.piji/prompts/review.md` or `.piji/prompts/review.md` becomes the `/review`
command, which sends the file's text with the arguments filled in (`$1`, `$@`, `${1:-default}`). An optional
`description` and `argument-hint` in the frontmatter show in `/help`. Unlike skills, prompts are not shown to the
model. `--prompt <path>` loads more; `--no-prompts` skips the default directories.

```markdown
---
description: Review staged changes
argument-hint: "[focus]"
---
Review the staged changes. Focus on ${1:-correctness and error handling}.
```

When the conversation nears the model's context window, piji summarizes the older part and keeps the recent
messages, as Pi does; `/compact` does it on demand. Tune it in `~/.piji/settings.json` or `.piji/settings.json`:

```json
{"compaction": {"enabled": true, "reserveTokens": 16384, "keepRecentTokens": 20000}}
```

Extensions add tools, commands and event handlers. They come in two kinds:

- **Jars** (see [Libraries](#libraries)). The JVM build loads every jar in `.piji/extensions/` and
  `~/.piji/extensions/`, the jars or directories listed in the `extensions` setting, and those given with
  `-e <path>`. The native binary cannot load jars, so use `piji-<version>-jvm.zip` for them.
- **Processes**, written in any language, that talk JSON-RPC over stdin and stdout
  ([protocol](docs/extensions.md)). Both builds run them. List the command in the `extensions` setting; it runs
  in the directory of the settings file:

  ```json
  {"extensions": [{"command": ["python3", "extensions/todo.py"]}]}
  ```

  [`examples/process-extension/todo.py`](examples/process-extension/todo.py) is the todo extension in Python.

`--no-extensions` keeps only the `-e` jars. Extension commands show in `/help`. An extension runs with your
permissions, and a project's `.piji/extensions/` and `.piji/settings.json` are used too, so only run piji in
repositories you trust.

`--mode rpc` keeps piji running and takes JSON commands on stdin (`prompt`, `steer`, `abort`, `set_model`,
`compact`, `bash`, ...), writing responses and events to stdout, one per line. Editors and programs in other
languages use it to drive piji; see [docs/rpc.md](docs/rpc.md).

## Libraries

piji is library-first. The CLI sits on top of four modules you can use on their own:

| Module | What it does |
|---|---|
| `piji-ai` | Streaming LLM API: messages, providers (Anthropic, OpenAI Responses, Google Gemini, OpenAI-compatible), model registry, tool schemas |
| `piji-agent` | The agent loop: tool calls, steering and follow-up messages, abort, events |
| `piji-session` | For long-lived conversations: an agent that keeps its session in your own database, branching, and compaction |
| `piji-coding-agent` | Coding tools, system prompt, context files, skills, prompts, settings, sessions and compaction |

See [Install](#the-libraries) for the Maven coordinates.

[`examples/minimal-agent`](examples/minimal-agent) shows a hand-written agent loop on `piji-ai`.

[`examples/http-agent`](examples/http-agent) serves an agent over HTTP with only `piji-agent` and the JDK's
HTTP server. Each conversation keeps its own `Agent`, and each reply streams as server-sent events
(`text_delta`, `tool_start`, `tool_end`, `done`). The example has one tool, `current_time`. Run it with a model
whose API key is in the environment, or with no model to use a scripted offline one, then open
`http://127.0.0.1:8080/` for a chat page, or use curl:

```sh
./gradlew :examples:http-agent:run --args="anthropic/claude-sonnet-5-5"
id=$(curl -s -X POST localhost:8080/sessions | jq -r .id)
curl -N -X POST localhost:8080/sessions/$id/messages -d '{"text": "What time is it in Tokyo?"}'
```

It listens on the loopback address only and has no authentication; add your own before serving others.

[`examples/chat-agent`](examples/chat-agent) is a support chat in the terminal with only `piji-session`. It keeps each
chat in a file, goes on where it stopped when you start it again, and summarizes a chat that gets too long. Without
a model it uses a scripted offline one with a tiny context window, so you see a summary after a few messages:

```sh
./gradlew -q --console=plain :examples:chat-agent:run --args="--chat ann"
./gradlew -q --console=plain :examples:chat-agent:run --args="anthropic/claude-sonnet-5-5 --chat ann2"
```

To store conversations in your own database, see [docs/sessions.md](docs/sessions.md).

Extensions add tools and commands to a coding session and react to its events. An extension implements
`PijiExtension` and is passed to `SessionOptions.Builder.extensions`:

```java
PijiExtension guard = api -> api.onToolCall((call, ctx) ->
        call.toolName().equals("bash") && call.input().path("command").asString().contains("rm -rf")
                ? ToolCallDecision.block("rm -rf is not allowed here")
                : ToolCallDecision.allow());

var session = AgentSession.create(SessionOptions.builder(model).extensions(List.of(guard)).build());
```

`ExtensionApi` also has `registerTool`, `registerCommand`, `on(eventType, handler)` and `onToolResult`.
[`examples/extension`](examples/extension) uses each of them in a todo-list extension. To load an extension in the
CLI, list its class in `META-INF/services/com.goodspb.piji.coding.extension.PijiExtension` and put the jar in
`~/.piji/extensions/`; the jar needs only its own classes:

```sh
./gradlew :examples:extension:jar
mkdir -p ~/.piji/extensions && cp examples/extension/build/libs/extension-*.jar ~/.piji/extensions/
```

`ExtensionLoader.load` finds and loads extensions as the CLI does, and `ProcessExtension` runs a process
extension in a session of your own.

## Build from source

You need JDK 21. The native build also needs GraalVM for JDK 21.

```sh
./gradlew check                       # build and run the tests
./gradlew :piji-cli:installDist       # JVM build in piji-cli/build/install/piji/bin/piji
./gradlew :piji-cli:nativeCompile     # native binary in piji-cli/build/native/nativeCompile/piji
```

Tests never call a real model; they use a scripted fake provider.

## Acknowledgements

piji is modeled on [Pi](https://github.com/earendil-works/pi) by Earendil Inc. Its behavior, and some of its
model-facing prompts, tool descriptions and messages, come from Pi. Pi's MIT license notice is included in
[LICENSE](LICENSE).

## License

[MIT](LICENSE)
