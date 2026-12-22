package com.goodspb.piji.examples.http;

import com.goodspb.piji.agent.Agent;
import com.goodspb.piji.agent.Subscription;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletionException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The HTTP API:
 *
 * <ul>
 *   <li>{@code GET /}: the chat page
 *   <li>{@code POST /sessions}: starts a conversation, answers {@code {"id": ...}}
 *   <li>{@code GET /sessions/{id}}: the conversation's messages
 *   <li>{@code POST /sessions/{id}/messages} with {@code {"text": ...}}: runs the agent and streams its events
 *   <li>{@code POST /sessions/{id}/abort}: aborts the running request
 *   <li>{@code DELETE /sessions/{id}}: ends the conversation
 * </ul>
 *
 * <p>Errors are JSON objects with an {@code error} message.
 */
final class Routes implements HttpHandler {

    /** The largest request body accepted. */
    static final int MAX_BODY_BYTES = 1 << 20;

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final String JSON_TYPE = "application/json; charset=utf-8";

    private final Sessions sessions;
    private final byte[] page;

    /** A request that cannot be served, answered with a status and a message. */
    private static final class HttpError extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** The HTTP status. */
        private final int status;

        HttpError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /**
     * Creates the routes.
     *
     * @param sessions the conversations
     */
    Routes(Sessions sessions) {
        this.sessions = sessions;
        this.page = resource("index.html");
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            route(exchange);
        } catch (HttpError e) {
            respond(exchange, e.status, NODES.objectNode().put("error", e.getMessage()));
        } catch (RuntimeException e) {
            respond(exchange, 500, NODES.objectNode().put("error", "Internal error"));
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        List<String> path = Arrays.stream(exchange.getRequestURI().getPath().split("/"))
                .filter(part -> !part.isEmpty())
                .toList();
        switch (path.size()) {
            case 0 -> {
                allow(method, "GET");
                send(exchange, 200, "text/html; charset=utf-8", page);
            }
            case 1 -> {
                sessionsRoot(path);
                allow(method, "POST");
                Sessions.Session session = sessions.create()
                        .orElseThrow(() -> new HttpError(503, "Too many sessions; delete one first"));
                respond(exchange, 201, NODES.objectNode().put("id", session.id()));
            }
            case 2 -> {
                sessionsRoot(path);
                Sessions.Session session = session(path.get(1));
                switch (method) {
                    case "GET" -> respond(exchange, 200, TranscriptJson.encode(session.agent().state().messages()));
                    case "DELETE" -> {
                        sessions.delete(session.id());
                        empty(exchange);
                    }
                    default -> throw new HttpError(405, "Use GET or DELETE");
                }
            }
            case 3 -> {
                sessionsRoot(path);
                Sessions.Session session = session(path.get(1));
                allow(method, "POST");
                switch (path.get(2)) {
                    case "messages" -> message(exchange, session);
                    case "abort" -> {
                        session.agent().abort();
                        empty(exchange);
                    }
                    default -> throw notFound();
                }
            }
            default -> throw notFound();
        }
    }

    /** Runs the agent on the message and streams its events until the run ends. */
    private void message(HttpExchange exchange, Sessions.Session session) throws IOException {
        JsonNode text = readJson(exchange).path("text");
        if (!text.isString() || text.asString().isBlank()) {
            throw new HttpError(400, "Expected {\"text\": \"...\"} with some text");
        }
        if (!session.busy().compareAndSet(false, true)) {
            throw new HttpError(409, "This session is already answering a message");
        }
        try {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0);
            try (var stream = new SseStream(exchange.getResponseBody())) {
                stream(session.agent(), text.asString(), stream);
            }
        } finally {
            session.busy().set(false);
        }
    }

    private static void stream(Agent agent, String text, SseStream stream) {
        Subscription subscription = agent.subscribe(event -> {
            for (SseEvent sse : EventMapper.map(event)) {
                if (!stream.send(sse)) {
                    // The client went away: stop the run instead of paying for an answer nobody reads.
                    agent.abort();
                    return;
                }
            }
        });
        try {
            agent.prompt(text).join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            stream.send(new SseEvent("error", NODES.objectNode().put("message", String.valueOf(cause.getMessage()))));
            stream.send(new SseEvent("done", NODES.objectNode().put("stopReason", "error")));
        } finally {
            subscription.close();
        }
    }

    private Sessions.Session session(String id) {
        return sessions.find(id).orElseThrow(() -> new HttpError(404, "No session " + id));
    }

    private static void sessionsRoot(List<String> path) {
        if (!path.getFirst().equals("sessions")) {
            throw notFound();
        }
    }

    private static void allow(String method, String allowed) {
        if (!method.equals(allowed)) {
            throw new HttpError(405, "Use " + allowed);
        }
    }

    private static HttpError notFound() {
        return new HttpError(404, "Not found");
    }

    private static JsonNode readJson(HttpExchange exchange) throws IOException {
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readNBytes(MAX_BODY_BYTES + 1);
        }
        if (body.length > MAX_BODY_BYTES) {
            throw new HttpError(413, "The request body is larger than " + MAX_BODY_BYTES + " bytes");
        }
        try {
            return JSON.readTree(body);
        } catch (JacksonException e) {
            throw new HttpError(400, "The request body is not JSON");
        }
    }

    private static void respond(HttpExchange exchange, int status, ObjectNode body) throws IOException {
        send(exchange, status, JSON_TYPE, body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void empty(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(204, -1);
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static byte[] resource(String name) {
        try (InputStream in = Routes.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource " + name);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
