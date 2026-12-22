#!/usr/bin/env python3
"""A piji extension in Python: the same todo extension as examples/extension, run as a process.

piji talks to it with JSON-RPC 2.0 over stdin and stdout, one JSON object per line (see docs/extensions.md).
It uses only the standard library. Add it to ~/.piji/settings.json:

    {"extensions": [{"command": ["python3", "/path/to/todo.py"]}]}

Anything written to stderr is shown only when the extension fails, so print debugging output there.
"""

from __future__ import annotations

import json
import re
import sys
import threading
from typing import Any, Callable

Json = dict[str, Any]

TOOL = {
    "name": "todo",
    "label": "Todo",
    "description": "Keep a todo list for the current task: add an item, mark one done by id, or list them all.",
    "snippet": "Keep a todo list for multi-step tasks",
    "guidelines": ["For tasks with several steps, add each step with todo first and mark it done when finished."],
    "parameters": {
        "type": "object",
        "properties": {
            "action": {"type": "string", "enum": ["add", "done", "list"], "description": "What to do"},
            "text": {"type": "string", "description": "The item to add (for add)"},
            "id": {"type": "integer", "description": "The item to mark done (for done)"},
        },
        "required": ["action"],
    },
}


class Peer:
    """Reads and writes JSON-RPC messages. Requests to piji wait for their answer on this thread."""

    def __init__(self) -> None:
        self.next_id = 1
        self.queued: list[Json] = []
        self.lock = threading.Lock()

    def send(self, message: Json) -> None:
        message["jsonrpc"] = "2.0"
        with self.lock:
            sys.stdout.write(json.dumps(message) + "\n")
            sys.stdout.flush()

    def receive(self) -> Json | None:
        if self.queued:
            return self.queued.pop(0)
        line = sys.stdin.readline()
        return json.loads(line) if line else None

    def respond(self, request_id: Any, result: Any) -> None:
        self.send({"id": request_id, "result": result})

    def call(self, method: str, params: Json) -> Any:
        """Sends a request to piji and returns its result; messages that arrive meanwhile are kept for later."""
        request_id = self.next_id
        self.next_id += 1
        self.send({"id": request_id, "method": method, "params": params})
        while True:
            line = sys.stdin.readline()
            if not line:
                sys.exit(0)
            message = json.loads(line)
            if "method" not in message and message.get("id") == request_id:
                if "error" in message:
                    raise RuntimeError(message["error"].get("message", "error"))
                return message.get("result")
            self.queued.append(message)


class Todos:
    def __init__(self) -> None:
        self.items: list[Json] = []

    def add(self, text: str) -> Json:
        self.items.append({"id": len(self.items) + 1, "text": text, "done": False})
        return self.items[-1]

    def complete(self, item_id: Any) -> bool:
        if not isinstance(item_id, int) or not 1 <= item_id <= len(self.items):
            return False
        self.items[item_id - 1]["done"] = True
        return True

    def open(self) -> int:
        return sum(1 for item in self.items if not item["done"])

    def render(self) -> str:
        if not self.items:
            return "No todos."
        return "\n".join(("[x] " if item["done"] else "[ ] ") + f"{item['id']}. {item['text']}" for item in self.items)


def text_result(text: str, is_error: bool = False) -> Json:
    return {"content": [{"type": "text", "text": text}], "isError": is_error}


def is_rm_rf(command: str) -> bool:
    words = [word for word in re.split(r"[\s;&|]+", command.strip()) if word]
    for i, word in enumerate(words):
        if word != "rm":
            continue
        recursive = force = False
        for flag in words[i + 1:]:
            if not flag.startswith("-"):
                break
            if flag.startswith("--"):
                recursive |= flag == "--recursive"
                force |= flag == "--force"
            else:
                recursive |= "r" in flag or "R" in flag
                force |= "f" in flag
        if recursive and force:
            return True
    return False


class TodoExtension:
    def __init__(self, peer: Peer) -> None:
        self.peer = peer
        self.todos = Todos()
        self.turns = 0
        self.tool_calls = 0

    def initialize(self, params: Json) -> Json:
        return {
            "tools": [TOOL],
            "commands": [{"name": "todos", "description": "Show the todo list"}],
            "events": ["agent_start", "turn_end", "agent_end", "tool_call"],
        }

    def execute(self, params: Json) -> Json:
        args = params.get("args", {})
        action = args.get("action")
        if action == "add":
            text = str(args.get("text", "")).strip()
            if not text:
                return text_result("add needs a non-empty text", True)
            item = self.todos.add(text)
            return text_result(f"Added {item['id']}. {item['text']}\n\n{self.todos.render()}")
        if action == "done":
            if self.todos.complete(args.get("id")):
                return text_result(self.todos.render())
            return text_result(f"No todo with id {args.get('id')}\n\n{self.todos.render()}", True)
        return text_result(self.todos.render())

    def command(self, params: Json) -> None:
        if params.get("name") == "todos":
            self.peer.call("notify", {"message": self.todos.render()})
        return None

    def tool_call(self, params: Json) -> Json | None:
        if params.get("toolName") == "bash" and is_rm_rf(str(params.get("input", {}).get("command", ""))):
            return {"block": "rm -rf is blocked by the todo extension; delete files one by one"}
        return None

    def event(self, event: Json) -> None:
        kind = event.get("type")
        if kind == "agent_start":
            self.turns = self.tool_calls = 0
        elif kind == "turn_end":
            self.turns += 1
            self.tool_calls += len(event.get("toolResults", []))
        elif kind == "agent_end":
            self.peer.call("notify", {"message": f"[todo] {self.turns} turns, {self.tool_calls} tool calls, "
                                                 f"{self.todos.open()} open todos"})


def main() -> None:
    peer = Peer()
    extension = TodoExtension(peer)
    handlers: dict[str, Callable[[Json], Any]] = {
        "initialize": extension.initialize,
        "tool/execute": extension.execute,
        "command/run": extension.command,
        "tool_call": extension.tool_call,
    }
    while True:
        message = peer.receive()
        if message is None:
            return
        method = message.get("method")
        params = message.get("params") or {}
        if method == "shutdown":
            return
        if method == "event":
            extension.event(params.get("event", {}))
        elif method in handlers:
            try:
                peer.respond(message["id"], handlers[method](params))
            except Exception as error:  # Report the failure to piji instead of dying.
                peer.send({"id": message["id"], "error": {"code": -32603, "message": str(error)}})
        elif "id" in message and method is not None:
            peer.send({"id": message["id"], "error": {"code": -32601, "message": f"Method not found: {method}"}})


if __name__ == "__main__":
    main()
