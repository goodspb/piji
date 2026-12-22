# Process extensions

A process extension is a program, in any language, that piji starts and talks to over its stdin and stdout
with [JSON-RPC 2.0](https://www.jsonrpc.org/specification). It can do what a Java extension does: add tools,
add slash commands, watch agent events, block tool calls and rewrite tool results. Both the JVM build and the
native binary run process extensions. [`examples/process-extension/todo.py`](../examples/process-extension/todo.py)
is a complete one in Python, using only the standard library.

## Configuration

List the command in the `extensions` setting of `~/.piji/settings.json` or of a project's
`.piji/settings.json`, next to any jar paths:

```json
{
  "extensions": [
    "jars/my-extension.jar",
    {"command": ["python3", "extensions/todo.py"]}
  ]
}
```

- `command` is the program and its arguments, a non-empty list of strings. It is run directly, not through a
  shell.
- The process runs in the directory of the settings file that lists it: `~/.piji` for the global file, the
  project's `.piji` for a project file. So relative paths in the command are relative to that directory.
- It inherits piji's environment.
- `--no-extensions` turns process extensions off.

piji starts the process when it creates the first session and keeps it for later sessions, such as after
`/new`. When piji exits it sends `shutdown`, closes the process's stdin, and stops the process if it has not
exited two seconds later.

A project's settings start their processes too: only run piji in repositories you trust.

## Framing

Each message is one JSON object on one line, in both directions, encoded in UTF-8. Lines end with a line feed;
a carriage return before it is ignored. Write nothing else to stdout. Flush after each line.

Standard error is not shown while the extension works. piji keeps its last 40 lines and shows them when the
process exits unexpectedly, so write debugging output there.

## Lifecycle

1. piji sends the `initialize` request. The process must answer within 10 seconds.
2. piji registers what the answer declares, then sends requests and notifications as the session runs.
3. The process may send its own requests to piji while it handles one of piji's.
4. piji sends the `shutdown` notification and closes stdin. The process should exit.

If the process cannot start, does not answer `initialize` in time, or answers with something invalid, piji
reports the error and runs without the extension.

## Requests from piji

### `initialize`

```json
{"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1, "cwd": "/home/me/project"}}
```

`cwd` is the session's working directory. Answer with what the extension provides; every field is optional:

```json
{"jsonrpc": "2.0", "id": 1, "result": {
  "tools": [{
    "name": "todo",
    "label": "Todo",
    "description": "Keep a todo list for the current task.",
    "parameters": {"type": "object", "properties": {"text": {"type": "string"}}},
    "snippet": "Keep a todo list for multi-step tasks",
    "guidelines": ["Add each step with todo first."]
  }],
  "commands": [{"name": "todos", "description": "Show the todo list"}],
  "events": ["agent_start", "turn_end", "agent_end", "tool_call"]
}}
```

- **tools**: `name`, `description` and `parameters` (a JSON Schema object) are required. `label` defaults to
  the name. `snippet` lists the tool in the system prompt and each of `guidelines` becomes a rule there, as
  for built-in tools. A tool named like a built-in one replaces it.
- **commands**: `name` is required; `description` shows in `/help`. A name a built-in command or an earlier
  extension took is skipped with a warning.
- **events**: the event types to receive as `event` notifications (see [Events](#events)), plus `tool_call`
  and `tool_result` to receive those requests.

### `tool/execute`

The model called one of the extension's tools.

```json
{"jsonrpc": "2.0", "id": 2, "method": "tool/execute",
 "params": {"toolCallId": "call_1", "name": "todo", "args": {"text": "write tests"}}}
```

Answer with the result. `content` is a list of `{"type": "text", "text": ...}` and
`{"type": "image", "mimeType": ..., "data": <base64>}` blocks, which the model sees. `details` is optional data
for the session record and is not sent to the model. `isError` defaults to `false`.

```json
{"jsonrpc": "2.0", "id": 2, "result": {"content": [{"type": "text", "text": "Added 1. write tests"}],
 "details": {"count": 1}, "isError": false}}
```

Answering with a JSON-RPC error makes the tool call fail with the error's message.

### `command/run`

The user ran one of the extension's commands. `args` is the text after the command name, trimmed.

```json
{"jsonrpc": "2.0", "id": 3, "method": "command/run", "params": {"name": "todos", "args": ""}}
```

Answer with `null` when the command is done. Commands run even while the agent is working.

### `tool_call`

Sent before every tool call when `events` includes `tool_call`, after piji's own checks. Answer with `null` to
allow the call or `{"block": "reason"}` to block it; the model sees the reason as the tool's error.

```json
{"jsonrpc": "2.0", "id": 4, "method": "tool_call",
 "params": {"toolCallId": "call_2", "toolName": "bash", "input": {"command": "rm -rf build"}}}
```

An error answer, or a process that has exited, blocks the call.

### `tool_result`

Sent after every tool call when `events` includes `tool_result`. `result` is the result so far, after earlier
extensions' changes.

```json
{"jsonrpc": "2.0", "id": 5, "method": "tool_result", "params": {"toolCallId": "call_2", "toolName": "read",
 "input": {"path": "a.txt"}, "result": {"content": [{"type": "text", "text": "..."}], "details": null,
 "isError": false}}}
```

Answer with `null` to keep it, or with an object holding any of `content`, `details` and `isError` to replace
those fields.

## Notifications from piji

### `event`

An agent event of a type listed in `events`. The event has the same shape as in `piji --mode json` and RPC
mode: `agent_start`, `turn_start`, `message_start`, `message_update`, `message_end`, `tool_execution_start`,
`tool_execution_update`, `tool_execution_end`, `turn_end` and `agent_end`.

```json
{"jsonrpc": "2.0", "method": "event", "params": {"event": {"type": "agent_end", "messages": []}}}
```

### `$/cancel`

The user aborted while a `tool/execute` request was running. `id` is that request's id. piji stops waiting for
the answer; an answer that still arrives is ignored.

```json
{"jsonrpc": "2.0", "method": "$/cancel", "params": {"id": 2}}
```

### `shutdown`

piji is exiting. Exit soon; stdin closes right after.

## Requests to piji

The process may send these once piji has called it at least once, which gives them a session to act on. They
are answered in the order they arrive.

| Method | Params | Result |
|---|---|---|
| `context/get` | none | `{"cwd", "model": {"provider", "id"}, "thinkingLevel", "isIdle"}` |
| `sendUserMessage` | `{"text"}` | `null`. Starts a run with the message, or queues it as a follow-up while the agent is working |
| `abort` | none | `null`. Aborts the current run |
| `notify` | `{"message"}` | `null`. Shows the message to the user |

Unknown methods get the JSON-RPC error `-32601`. Invalid params get `-32602`.

To make a command's message appear before the command ends, wait for the answer to `notify` before answering
`command/run`.

## Notifications to piji

### `tool/update`

Progress for a running tool call, shown while it runs. `partial` has the shape of a `tool/execute` result.

```json
{"jsonrpc": "2.0", "method": "tool/update",
 "params": {"toolCallId": "call_1", "partial": {"content": [{"type": "text", "text": "50%"}]}}}
```

## Errors

When the process exits, its pending requests fail with a message that includes its exit code and its last
standard error lines. After that its tools fail, its `tool_call` hook blocks every call, and its commands
report the error. Its events are dropped after the first failure is reported.
