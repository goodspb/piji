"""A stand-in for the model APIs, for native-smoke.sh: prints its port, then serves until it is killed.

The first request of a conversation gets a recorded reply that thinks and calls a tool. The request after it must
replay both and carry the tool's result; it gets a text reply. Each request body is appended to the log file.
Usage: fake-model-server.py <fixtures directory> <log file>
"""

import http.server
import json
import pathlib
import sys

fixtures = pathlib.Path(sys.argv[1])
log = pathlib.Path(sys.argv[2])


def sse(*events):
    """Encodes events; those with a type also carry it as the SSE event name, as the real APIs do."""
    return "".join(
        (f"event: {event['type']}\n" if "type" in event else "") + f"data: {json.dumps(event)}\n\n" for event in events
    ).encode()


# Per path: the recorded first reply, what the next request must contain, and the last reply.
APIS = {
    "/v1/messages": (
        "anthropic-messages/thinking-tool-use.sse",
        ["thinking", "redacted_thinking", "tool_use", "tool_result", "EqQBCgIYAhIM1gbcDa9GJwZA2b3h", "input_schema"],
        sse(
            {"type": "message_start", "message": {"id": "m", "usage": {"input_tokens": 1, "output_tokens": 1}}},
            {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}},
            {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "Tool ran."}},
            {"type": "content_block_stop", "index": 0},
            {"type": "message_delta", "delta": {"stop_reason": "end_turn"}, "usage": {"output_tokens": 2}},
            {"type": "message_stop"},
        ),
    ),
    "/v1/chat/completions": (
        "openai-completions/reasoning-tool-calls.sse",
        ["tool_calls", "tool_call_id", "call_a", "parameters"],
        sse(
            {"id": "c", "choices": [{"index": 0, "delta": {"content": "Tool ran."}, "finish_reason": None}]},
            {"id": "c", "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]},
        )
        + b"data: [DONE]\n\n",
    ),
    "/v1/responses": (
        "openai-responses/reasoning-tool-call.sse",
        ["reasoning", "gAAAA-enc", "function_call", "function_call_output", "call_1", "parameters"],
        sse(
            {"type": "response.output_item.added", "output_index": 0, "item": {"type": "message", "id": "m2"}},
            {"type": "response.output_text.delta", "output_index": 0, "delta": "Tool ran."},
            {
                "type": "response.output_item.done",
                "output_index": 0,
                "item": {"type": "message", "id": "m2", "content": [{"type": "output_text", "text": "Tool ran."}]},
            },
            {"type": "response.completed", "response": {"status": "completed"}},
        ),
    ),
    "/v1beta/models/m:streamGenerateContent?alt=sse": (
        "google/thinking-tool-call.sse",
        ["thought", "functionCall", "functionResponse", "Q2lRQmZ3PT0=", "parametersJsonSchema"],
        sse({"candidates": [{"content": {"role": "model", "parts": [{"text": "Tool ran."}]}, "finishReason": "STOP"}]}),
    ),
}


class Handler(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers["content-length"])).decode()
        with log.open("a") as file:
            file.write(f"{self.path} {body}\n")
        first, replayed, last = APIS[self.path]
        if "please fail" in body:
            self.reply(400, "application/json", b'{"error":{"type":"invalid_request_error","message":"bad"}}')
        elif not any(result in body for result in ('"tool_result"', '"tool_call_id"', '"function_call_output"', '"functionResponse"')):
            self.reply(200, "text/event-stream", (fixtures / first).read_bytes())
        else:
            missing = [text for text in replayed if f'"{text}"' not in body]
            if missing:
                error = json.dumps({"error": {"message": f"the request lacks {missing}"}})
                self.reply(400, "application/json", error.encode())
            else:
                self.reply(200, "text/event-stream", last)

    def reply(self, status, content_type, body):
        self.send_response(status)
        self.send_header("content-type", content_type)
        self.send_header("content-length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
print(server.server_port, flush=True)
server.serve_forever()
