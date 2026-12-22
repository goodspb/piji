package com.goodspb.piji.coding.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A JSON-RPC 2.0 peer over a pair of streams, one JSON object per line. Lines end at LF; a CR before the LF is
 * dropped. A reader thread matches responses to requests by id and handles notifications, so both keep the
 * order they arrived in: a tool's progress comes before its result. Requests from the peer are handled one at a
 * time, in arrival order, on a thread of their own, so a slow handler never stops responses from arriving.
 */
public final class JsonRpcConnection implements AutoCloseable {

    /** JSON-RPC's code for a line that is not JSON. */
    public static final int PARSE_ERROR = -32700;
    /** JSON-RPC's code for a message that is not a request, notification or response. */
    public static final int INVALID_REQUEST = -32600;
    /** JSON-RPC's code for an unknown method. */
    public static final int METHOD_NOT_FOUND = -32601;
    /** JSON-RPC's code for bad parameters. */
    public static final int INVALID_PARAMS = -32602;
    /** JSON-RPC's code for a handler that failed. */
    public static final int INTERNAL_ERROR = -32603;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final String name;
    private final InputStream in;
    private final OutputStream out;
    private final Handler handler;
    private final Supplier<String> closedMessage;
    private final ExecutorService dispatcher;
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong(1);
    private final Object writeLock = new Object();
    private volatile boolean closed;
    private @Nullable Thread reader;

    /** Handles what the peer sends. */
    public interface Handler {

        /**
         * Answers a request.
         *
         * @param method the method
         * @param params the parameters; an empty object when the peer sent none
         * @return the result; JSON null for none
         * @throws RemoteException to answer with an error of the exception's code
         * @throws Exception to answer with an internal error carrying the exception's message
         */
        JsonNode request(String method, JsonNode params) throws Exception;

        /**
         * Handles a notification, on the reader thread, so it must be quick. What it throws is dropped, as a
         * notification has no answer.
         *
         * @param method the method
         * @param params the parameters; an empty object when the peer sent none
         */
        void notification(String method, JsonNode params);
    }

    /** A JSON-RPC error: one the peer answered with, or one a handler answers with. */
    public static final class RemoteException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /** The JSON-RPC error code. */
        private final int code;

        /**
         * Creates the error.
         *
         * @param code the JSON-RPC error code
         * @param message the message
         */
        public RemoteException(int code, String message) {
            super(message);
            this.code = code;
        }

        /**
         * Returns the JSON-RPC error code.
         *
         * @return the code
         */
        public int code() {
            return code;
        }
    }

    /**
     * A request sent.
     *
     * @param id the request's id, for cancelling it
     * @param result the result
     */
    public record Call(long id, CompletableFuture<JsonNode> result) {}

    /**
     * Creates a connection; {@link #start} begins reading.
     *
     * @param name names the connection's threads
     * @param in what the peer writes
     * @param out what the peer reads
     * @param handler handles the peer's requests and notifications
     * @param closedMessage the message pending requests fail with once the input ends
     */
    public JsonRpcConnection(String name, InputStream in, OutputStream out, Handler handler,
            Supplier<String> closedMessage) {
        this.name = name;
        this.in = in;
        this.out = out;
        this.handler = handler;
        this.closedMessage = closedMessage;
        this.dispatcher = Executors.newSingleThreadExecutor(runnable -> daemon(name + "-dispatch", runnable));
    }

    /** Starts reading the peer's messages. */
    public synchronized void start() {
        if (reader == null) {
            reader = daemon(name + "-read", this::readLoop);
            reader.start();
        }
    }

    /**
     * Sends a request.
     *
     * @param method the method
     * @param params the parameters
     * @return the request's id and its result, which fails with {@link RemoteException} if the peer answers
     *     with an error, or with {@link IOException} once the connection is closed
     */
    public Call request(String method, JsonNode params) {
        long id = nextId.getAndIncrement();
        var result = new CompletableFuture<JsonNode>();
        result.whenComplete((value, error) -> pending.remove(id));
        if (closed) {
            result.completeExceptionally(new IOException(closedMessage.get()));
            return new Call(id, result);
        }
        pending.put(id, result);
        ObjectNode message = envelope().put("id", id).put("method", method);
        message.set("params", params);
        try {
            write(message);
        } catch (IOException e) {
            result.completeExceptionally(e);
        }
        if (closed) {
            result.completeExceptionally(new IOException(closedMessage.get()));
        }
        return new Call(id, result);
    }

    /**
     * Sends a notification.
     *
     * @param method the method
     * @param params the parameters
     * @throws UncheckedIOException if the connection is closed or cannot be written
     */
    public void notify(String method, JsonNode params) {
        if (closed) {
            throw new UncheckedIOException(new IOException(closedMessage.get()));
        }
        ObjectNode message = envelope().put("method", method);
        message.set("params", params);
        try {
            write(message);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Returns whether the connection is closed: the input ended or {@link #close} was called.
     *
     * @return whether it is closed
     */
    public boolean isClosed() {
        return closed;
    }

    /** Closes the output, which tells the peer to exit, and fails the pending requests. */
    @Override
    public void close() {
        closed = true;
        try {
            synchronized (writeLock) {
                out.close();
            }
        } catch (IOException e) {
            // The peer is gone already.
        }
        failPending();
        dispatcher.shutdown();
    }

    private void readLoop() {
        try {
            String line;
            while ((line = readLine()) != null) {
                if (!line.isBlank()) {
                    receive(line);
                }
            }
        } catch (IOException e) {
            // The peer closed its output abruptly; the same as the end of the input.
        }
        closed = true;
        failPending();
        dispatcher.shutdown();
    }

    private void receive(String line) {
        JsonNode message;
        try {
            message = MAPPER.readTree(line);
        } catch (JacksonException e) {
            respondError(NODES.nullNode(), PARSE_ERROR, "Parse error: " + e.getOriginalMessage());
            return;
        }
        if (!message.isObject()) {
            respondError(NODES.nullNode(), INVALID_REQUEST, "Invalid request: expected an object");
            return;
        }
        JsonNode method = message.get("method");
        JsonNode id = message.get("id");
        if (method == null) {
            response(id, message);
        } else if (!method.isString()) {
            respondError(id == null ? NODES.nullNode() : id, INVALID_REQUEST, "Invalid request: method");
        } else {
            JsonNode params = message.path("params");
            JsonNode safeParams = params.isMissingNode() || params.isNull() ? NODES.objectNode() : params;
            if (id == null) {
                notification(method.asString(), safeParams);
            } else {
                dispatch(method.asString(), id, safeParams);
            }
        }
    }

    private void response(@Nullable JsonNode id, JsonNode message) {
        if (id == null || !id.canConvertToLong()) {
            return;
        }
        CompletableFuture<JsonNode> call = pending.get(id.asLong());
        if (call == null) {
            return;
        }
        JsonNode error = message.get("error");
        if (error != null && !error.isNull()) {
            call.completeExceptionally(new RemoteException(error.path("code").asInt(INTERNAL_ERROR),
                    error.path("message").asString("Unknown error")));
        } else {
            JsonNode result = message.get("result");
            call.complete(result == null ? NODES.nullNode() : result);
        }
    }

    private void notification(String method, JsonNode params) {
        try {
            handler.notification(method, params);
        } catch (RuntimeException e) {
            // A notification has no answer.
        }
    }

    private void dispatch(String method, JsonNode id, JsonNode params) {
        try {
            dispatcher.execute(() -> handle(method, id, params));
        } catch (RejectedExecutionException e) {
            // Closed while the message arrived; nothing is listening any more.
        }
    }

    private void handle(String method, JsonNode id, JsonNode params) {
        try {
            JsonNode result = handler.request(method, params);
            ObjectNode message = envelope();
            message.set("id", id);
            message.set("result", result);
            write(message);
        } catch (RemoteException e) {
            respondError(id, e.code(), String.valueOf(e.getMessage()));
        } catch (Exception e) {
            respondError(id, INTERNAL_ERROR, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private void respondError(JsonNode id, int code, String text) {
        ObjectNode message = envelope();
        message.set("id", id);
        message.putObject("error").put("code", code).put("message", text);
        try {
            write(message);
        } catch (IOException e) {
            // The peer is gone; its requests do not matter any more.
        }
    }

    private void write(ObjectNode message) throws IOException {
        byte[] bytes = (message.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            out.write(bytes);
            out.flush();
        }
    }

    private @Nullable String readLine() throws IOException {
        var line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                return decode(line);
            }
            line.write(b);
        }
        return line.size() == 0 ? null : decode(line);
    }

    private static String decode(ByteArrayOutputStream line) {
        String text = line.toString(StandardCharsets.UTF_8);
        return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
    }

    private void failPending() {
        var error = new IOException(closedMessage.get());
        pending.values().forEach(call -> call.completeExceptionally(error));
    }

    private static ObjectNode envelope() {
        return NODES.objectNode().put("jsonrpc", "2.0");
    }

    private static Thread daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }
}
