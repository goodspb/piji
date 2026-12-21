# RPC mode

`piji --mode rpc` runs the coding agent as a long-lived process that takes commands on stdin and writes
responses and events to stdout. Use it to drive piji from an editor or from another language. The protocol
matches Pi's RPC mode for the commands piji supports, so a Pi RPC client works for those commands.

```sh
piji --mode rpc --model anthropic/claude-sonnet-5-5
```

The usual options apply: `--model`, `--thinking`, `--tools`, `--system-prompt`, `--session`, `--continue`,
`--no-session` and so on. Prompts arrive as commands, so message arguments, `@file` arguments and `--resume`
are rejected.

## Framing

Each record is one JSON object on one line, in both directions.

- Records end with a line feed (`\n`) and nothing else. A trailing `\r` is removed, so CRLF input works.
  Other Unicode line separators (U+2028, U+2029) are ordinary characters inside a record.
- Input is UTF-8.
- When stdin closes, piji waits for the current run and any pending `compact` or `bash` to finish, then
  exits with status 0.

Diagnostics that are not part of the protocol go to stderr.

## Commands

Every command is an object with a `type`. An optional `id` (a string) is copied into the response, so
responses can be matched to commands. Commands are handled in order. All of them answer at once except
`compact` and `bash`, which answer when they end; other commands are handled in the meantime.

### prompt

```json
{"id": "1", "type": "prompt", "message": "List the files here", "images": [{"type": "image", "data": "<base64>", "mimeType": "image/png"}]}
```

Starts a run. `images` is optional. The response comes as soon as the run starts; the run's progress and
outcome arrive as events.

```json
{"id": "1", "type": "response", "command": "prompt", "success": true, "data": {"disposition": "started"}}
```

While a run or a compaction is active, the prompt must say how to queue the message with
`"streamingBehavior": "steer"` or `"followUp"`. The disposition is then `"queued"`. Without it the command
fails with `Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') to queue the message.`

Prompts starting with `/` expand skills (`/skill:name`) and prompts (`/name`) as in interactive mode.

### steer, follow_up

```json
{"type": "steer", "message": "Stop and check the tests first"}
{"type": "follow_up", "message": "Then update the changelog"}
```

Queue a message for the active run: `steer` is delivered after the current tool calls, `follow_up` when the
agent would otherwise stop. If no run is active, the message waits for the next one. The disposition is
`"queued"`. Images are not accepted here.

### abort

```json
{"type": "abort"}
```

Aborts the active run and answers once the agent is idle. Queued messages are kept.

### new_session

```json
{"type": "new_session", "parentSession": "/path/to/parent.jsonl"}
```

Aborts any run and starts an empty session. It is saved to disk unless piji was started with `--no-session`.
`parentSession` is optional and is recorded in the new session's header. Data: `{"cancelled": false}`.

### get_state

```json
{"type": "get_state"}
```

```json
{"type": "response", "command": "get_state", "success": true, "data": {
  "model": {"id": "claude-sonnet-5-5", "name": "Claude Sonnet 5.5", "api": "anthropic-messages", "provider": "anthropic", "...": "..."},
  "thinkingLevel": "medium",
  "isStreaming": false,
  "isCompacting": false,
  "sessionFile": "/home/me/.piji/sessions/...jsonl",
  "sessionId": "0193...",
  "messageCount": 5,
  "pendingMessageCount": 0
}}
```

`model` has the fields of a models.json entry: `id`, `name`, `api`, `provider`, `baseUrl`, `reasoning`,
`input`, `cost`, `contextWindow` and `maxTokens`. `sessionFile` is absent for an
in-memory session. `messageCount` includes the system message. `pendingMessageCount` counts queued steering
and follow-up messages.

### get_messages

```json
{"type": "get_messages"}
```

Data: `{"messages": [...]}`, the messages of the current context in the session file format.

### set_model

```json
{"type": "set_model", "provider": "openai", "modelId": "gpt-6.2-sol"}
```

Switches to an available model (one with credentials). Data: the model, in the `get_state` shape. Unknown
models fail with `Model not found: provider/id`.

### set_thinking_level

```json
{"type": "set_thinking_level", "level": "high"}
```

Levels: `off`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`. A model that does not support the level
uses the nearest one it does. Other values fail with `Invalid thinking level: x`.

### compact

```json
{"id": "7", "type": "compact", "customInstructions": "Keep the list of changed files"}
```

Summarizes older messages now. `customInstructions` is optional. The response comes when the compaction
ends:

```json
{"id": "7", "type": "response", "command": "compact", "success": true, "data": {"summary": "...", "firstKeptEntryId": "...", "tokensBefore": 52011, "usage": {"...": "..."}, "details": null}}
```

Compaction also emits `compaction_start` and `compaction_end` events.

### bash

```json
{"id": "8", "type": "bash", "command": "git status --short", "excludeFromContext": false}
```

Runs a shell command directly, without the model: `/bin/bash -c` in the working directory, with no timeout.
While it runs, its output (stdout and stderr merged) arrives in events that repeat the command's `id`:

```json
{"type": "bash_execution_update", "id": "8", "delta": " M README.md\n"}
```

The response comes when the command ends:

```json
{"id": "8", "type": "response", "command": "bash", "success": true, "data": {"output": " M README.md\n", "exitCode": 0, "cancelled": false, "truncated": false}}
```

`exitCode` is absent when the command was cancelled. Output beyond 2000 lines or 50 KB is cut to its tail:
`truncated` is then true, and `fullOutputPath` names a temporary file with all of it, or `fullOutputError`
says why it could not be saved.

The command and its output are saved in the session as a `bashExecution` message, and the model sees them
with the next prompt, unless `excludeFromContext` is true. A command that ends during a run is recorded
when the run ends, so the model sees it with the prompt after that.

### abort_bash

```json
{"type": "abort_bash"}
```

Cancels the running `bash` commands. Each still answers, with `cancelled: true` and the output so far.

## Errors

A failed command gets a response with `success: false` and an `error` message:

```json
{"id": "2", "type": "response", "command": "set_model", "success": false, "error": "Model not found: faux/gone"}
```

- A line that is not JSON: `"command": "parse"`, error `Failed to parse command: ...`.
- An unknown `type`: error `Unknown command: <type>`.
- A required field that is missing or not a string: error `Missing string field: <name>`.

## Events

Between responses, piji writes the agent's events in the `--mode json` format: `agent_start`, `turn_start`,
`message_start`, `message_update`, `message_end`, `tool_execution_start`, `tool_execution_update`,
`tool_execution_end`, `turn_end`, `agent_end`, plus `compaction_start`, `compaction_end` and
`bash_execution_update`. Field names are
camelCase and timestamps are milliseconds.

## Differences from Pi

piji implements a subset of Pi's commands. These are not supported yet and answer `Unknown command`:
`clear_queue`, `cycle_model`, `get_available_models`, `cycle_thinking_level`,
`get_available_thinking_levels`, `set_steering_mode`, `set_follow_up_mode`, `set_auto_compaction`,
`set_auto_retry`, `abort_retry`, `get_session_stats`, `export_html`, `switch_session`, `fork`, `clone`,
`get_fork_messages`, `get_entries`, `get_tree`, `get_last_assistant_text`, `set_session_name` and
`get_commands`.

Other differences:

- `get_state` has no `steeringMode`, `followUpMode`, `sessionName` or `autoCompactionEnabled`.
- `steer` and `follow_up` take no images.
- There are no extension UI requests, so the `handled` disposition never occurs.
