package com.goodspb.piji.coding.extension;

import com.goodspb.piji.agent.AfterToolCall;
import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.internal.JsonRpcConnection;
import com.goodspb.piji.coding.session.AgentEventJson;
import com.goodspb.piji.coding.session.MessageJson;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * An extension that runs as a process of its own and talks JSON-RPC 2.0 over its standard input and output,
 * one JSON object per line, so it can be written in any language. The process starts on the first
 * {@link #register}; its {@code initialize} answer declares the tools, commands and events it wants, which are
 * then registered like an in-process extension's. Later sessions reuse the process. The protocol is described
 * in {@code docs/extensions.md}.
 *
 * <p>The process's standard error is kept, last lines only, and shown when it fails. It is stopped by
 * {@link #close}, or when the JVM exits.
 */
public final class ProcessExtension implements PijiExtension, AutoCloseable {

    /** The protocol version sent in {@code initialize}. */
    public static final int PROTOCOL_VERSION = 1;

    /** How long the process may take to answer {@code initialize} by default. */
    public static final Duration DEFAULT_INITIALIZE_TIMEOUT = Duration.ofSeconds(10);

    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(2);
    private static final int STDERR_LINES = 40;
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final Map<String, Class<? extends AgentEvent>> EVENTS = Map.of(
            "agent_start", AgentEvent.AgentStart.class,
            "turn_start", AgentEvent.TurnStart.class,
            "message_start", AgentEvent.MessageStart.class,
            "message_update", AgentEvent.MessageUpdate.class,
            "message_end", AgentEvent.MessageEnd.class,
            "tool_execution_start", AgentEvent.ToolExecutionStart.class,
            "tool_execution_update", AgentEvent.ToolExecutionUpdate.class,
            "tool_execution_end", AgentEvent.ToolExecutionEnd.class,
            "turn_end", AgentEvent.TurnEnd.class,
            "agent_end", AgentEvent.AgentEnd.class);
    private static final String TOOL_CALL = "tool_call";
    private static final String TOOL_RESULT = "tool_result";

    private final Config config;
    private final Path cwd;
    private final Duration initializeTimeout;
    private final Deque<String> stderr = new ArrayDeque<>();
    private final Map<String, ToolContext> runningTools = new ConcurrentHashMap<>();
    private volatile @Nullable ExtensionContext context;
    private volatile boolean exitReported;
    private @Nullable Process process;
    private @Nullable JsonRpcConnection connection;
    private @Nullable Handshake handshake;
    private @Nullable IllegalStateException startFailure;
    private @Nullable Thread shutdownHook;

    /**
     * How to start an extension process.
     *
     * @param command the program and its arguments
     * @param directory the directory the process runs in
     */
    public record Config(List<String> command, Path directory) {

        /**
         * Copies the command.
         *
         * @param command the program and its arguments; not empty
         * @param directory the directory the process runs in
         */
        public Config {
            command = List.copyOf(command);
            if (command.isEmpty()) {
                throw new IllegalArgumentException("command is empty");
            }
            Objects.requireNonNull(directory, "directory");
        }
    }

    private record ToolSpec(String name, String label, String description, JsonNode parameters, String snippet,
            List<String> guidelines) {}

    private record CommandSpec(String name, String description) {}

    private record Handshake(List<ToolSpec> tools, List<CommandSpec> commands, Set<String> events) {}

    /**
     * Creates the extension; nothing starts until {@link #register}.
     *
     * @param config how to start the process
     * @param cwd the session's working directory, sent in {@code initialize}
     */
    public ProcessExtension(Config config, Path cwd) {
        this(config, cwd, DEFAULT_INITIALIZE_TIMEOUT);
    }

    /**
     * Creates the extension; nothing starts until {@link #register}.
     *
     * @param config how to start the process
     * @param cwd the session's working directory, sent in {@code initialize}
     * @param initializeTimeout how long the process may take to answer {@code initialize}
     */
    public ProcessExtension(Config config, Path cwd, Duration initializeTimeout) {
        this.config = Objects.requireNonNull(config, "config");
        this.cwd = Objects.requireNonNull(cwd, "cwd");
        this.initializeTimeout = Objects.requireNonNull(initializeTimeout, "initializeTimeout");
    }

    /**
     * Returns the command line, which names the extension in messages.
     *
     * @return the command joined by spaces
     */
    @Override
    public String name() {
        return String.join(" ", config.command());
    }

    /**
     * Starts the process if it is not running yet and registers what its {@code initialize} answer declares.
     * A process that failed to start is not started again.
     *
     * @param api the registration API
     * @throws IllegalStateException if the process cannot start, does not answer in time, or answers with
     *     something other than a valid declaration
     */
    @Override
    public synchronized void register(ExtensionApi api) {
        if (startFailure != null) {
            throw startFailure;
        }
        Handshake declared = handshake == null ? start() : handshake;
        for (ToolSpec tool : declared.tools()) {
            api.registerTool(new RemoteTool(tool));
        }
        for (CommandSpec command : declared.commands()) {
            api.registerCommand(command.name(), command.description(), (args, ctx) -> runCommand(command, args, ctx));
        }
        if (declared.events().stream().anyMatch(EVENTS::containsKey)) {
            api.on(AgentEvent.class, (event, ctx) -> onEvent(declared.events(), event, ctx));
        }
        if (declared.events().contains(TOOL_CALL)) {
            api.onToolCall(this::onToolCall);
        }
        if (declared.events().contains(TOOL_RESULT)) {
            api.onToolResult(this::onToolResult);
        }
    }

    /** Asks the process to exit, closes its input and stops it if it is still running after a short wait. */
    @Override
    public synchronized void close() {
        stop();
        Thread hook = shutdownHook;
        shutdownHook = null;
        if (hook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException e) {
                // The JVM is exiting; the hook is what called stop().
            }
        }
    }

    private Handshake start() {
        Process started;
        try {
            started = new ProcessBuilder(config.command()).directory(config.directory().toFile()).start();
        } catch (IOException e) {
            startFailure = new IllegalStateException("Cannot start the process: " + e.getMessage(), e);
            throw startFailure;
        }
        process = started;
        drainStderr(started);
        var rpc = new JsonRpcConnection("piji-extension", started.getInputStream(), started.getOutputStream(),
                new Peer(), this::exitMessage);
        connection = rpc;
        rpc.start();
        Thread hook = new Thread(this::stop, "piji-extension-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        shutdownHook = hook;
        try {
            Handshake declared = parseHandshake(initialize(rpc));
            handshake = declared;
            return declared;
        } catch (IllegalStateException e) {
            close();
            startFailure = e;
            throw e;
        }
    }

    private JsonNode initialize(JsonRpcConnection rpc) {
        ObjectNode params = NODES.objectNode().put("protocolVersion", PROTOCOL_VERSION).put("cwd", cwd.toString());
        CompletableFuture<JsonNode> result = rpc.request("initialize", params).result();
        try {
            return result.get(initializeTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IllegalStateException("No answer to initialize within " + initializeTimeout.toSeconds() + "s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for initialize", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("initialize failed: " + causeMessage(e), e.getCause());
        }
    }

    private static Handshake parseHandshake(JsonNode result) {
        if (!result.isObject()) {
            throw new IllegalStateException("initialize must answer with an object");
        }
        var tools = new ArrayList<ToolSpec>();
        for (JsonNode tool : list(result, "tools")) {
            String name = requiredText(tool, "name", "tool");
            JsonNode parameters = tool.path("parameters");
            if (!parameters.isObject()) {
                throw new IllegalStateException("Tool " + name + " needs a parameters object");
            }
            var guidelines = new ArrayList<String>();
            for (JsonNode rule : list(tool, "guidelines")) {
                if (!rule.isString()) {
                    throw new IllegalStateException("Tool " + name + " has a guideline that is not a string");
                }
                guidelines.add(rule.asString());
            }
            tools.add(new ToolSpec(name, tool.path("label").asString(name), requiredText(tool, "description", "tool"),
                    parameters.deepCopy(), tool.path("snippet").asString(""), List.copyOf(guidelines)));
        }
        var commands = new ArrayList<CommandSpec>();
        for (JsonNode command : list(result, "commands")) {
            commands.add(new CommandSpec(requiredText(command, "name", "command"),
                    command.path("description").asString("")));
        }
        var events = new LinkedHashSet<String>();
        for (JsonNode event : list(result, "events")) {
            String type = event.isString() ? event.asString() : "";
            if (!EVENTS.containsKey(type) && !type.equals(TOOL_CALL) && !type.equals(TOOL_RESULT)) {
                throw new IllegalStateException("Unknown event " + event);
            }
            events.add(type);
        }
        return new Handshake(List.copyOf(tools), List.copyOf(commands), Set.copyOf(events));
    }

    private static List<JsonNode> list(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new IllegalStateException(field + " must be a list");
        }
        var items = new ArrayList<JsonNode>();
        value.forEach(items::add);
        return items;
    }

    private static String requiredText(JsonNode node, String field, String what) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.asString().isBlank()) {
            throw new IllegalStateException("A " + what + " needs a " + field + " string: " + node);
        }
        return value.asString();
    }

    private void runCommand(CommandSpec command, String args, ExtensionContext ctx) throws Exception {
        context = ctx;
        await(rpc().request("command/run", NODES.objectNode().put("name", command.name()).put("args", args)));
    }

    private void onEvent(Set<String> wanted, AgentEvent event, ExtensionContext ctx) {
        context = ctx;
        ObjectNode encoded = AgentEventJson.encode(event);
        if (!wanted.contains(encoded.path("type").asString(""))) {
            return;
        }
        JsonRpcConnection rpc = rpc();
        if (rpc.isClosed() && exitReported) {
            return;
        }
        exitReported = rpc.isClosed();
        ObjectNode params = NODES.objectNode();
        params.set("event", encoded);
        rpc.notify("event", params);
    }

    private ToolCallDecision onToolCall(ToolCallEvent event, ExtensionContext ctx) {
        context = ctx;
        ObjectNode params = NODES.objectNode().put("toolCallId", event.toolCallId()).put("toolName", event.toolName());
        params.set("input", event.input());
        JsonNode answer = awaitUnchecked(rpc().request(TOOL_CALL, params));
        if (answer.isNull()) {
            return ToolCallDecision.allow();
        }
        JsonNode block = answer.path("block");
        if (!block.isString()) {
            throw new IllegalStateException("tool_call must answer with null or {\"block\": reason}: " + answer);
        }
        return ToolCallDecision.block(block.asString());
    }

    private AfterToolCall.@Nullable Replacement onToolResult(ToolResultEvent event, ExtensionContext ctx) {
        context = ctx;
        ObjectNode params = NODES.objectNode().put("toolCallId", event.toolCallId()).put("toolName", event.toolName());
        params.set("input", event.input());
        params.set("result", AgentEventJson.toolResult(event.result()).put("isError", event.result().isError()));
        JsonNode answer = awaitUnchecked(rpc().request(TOOL_RESULT, params));
        if (answer.isNull()) {
            return null;
        }
        if (!answer.isObject()) {
            throw new IllegalStateException("tool_result must answer with null or an object: " + answer);
        }
        JsonNode content = answer.get("content");
        JsonNode details = answer.get("details");
        JsonNode isError = answer.get("isError");
        return new AfterToolCall.Replacement(content == null ? null : MessageJson.userContents(content),
                details == null || details.isNull() ? null : details,
                isError == null || !isError.isBoolean() ? null : isError.asBoolean());
    }

    /**
     * One of the process's tools; a call is a {@code tool/execute} request. Its optional snippet and guidelines go
     * into the system prompt, as a built-in tool's do.
     */
    private final class RemoteTool implements CodingTool {
        private final ToolSpec spec;

        RemoteTool(ToolSpec spec) {
            this.spec = spec;
        }

        @Override
        public String name() {
            return spec.name();
        }

        @Override
        public String label() {
            return spec.label();
        }

        @Override
        public String description() {
            return spec.description();
        }

        @Override
        public JsonNode parameters() {
            return spec.parameters();
        }

        @Override
        public String snippet() {
            return spec.snippet();
        }

        @Override
        public List<String> guidelines() {
            return spec.guidelines();
        }

        @Override
        public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws Exception {
            JsonRpcConnection rpc = rpc();
            ObjectNode params = NODES.objectNode().put("toolCallId", toolCallId).put("name", spec.name());
            params.set("args", args);
            runningTools.put(toolCallId, ctx);
            JsonRpcConnection.Call call = rpc.request("tool/execute", params);
            CancellationToken.Registration registration = ctx.cancel().onCancel(() -> cancel(rpc, call));
            try {
                return toolResult(await(call));
            } catch (CancellationException e) {
                throw new IOException("Tool call aborted", e);
            } finally {
                registration.close();
                runningTools.remove(toolCallId);
            }
        }
    }

    /** Tells the process to stop the call and stops waiting for it. */
    private static void cancel(JsonRpcConnection rpc, JsonRpcConnection.Call call) {
        try {
            rpc.notify("$/cancel", NODES.objectNode().put("id", call.id()));
        } catch (RuntimeException e) {
            // The process is gone; the call fails on its own.
        }
        call.result().cancel(false);
    }

    private static ToolResult toolResult(JsonNode answer) {
        if (!answer.isObject()) {
            throw new IllegalStateException("tool/execute must answer with an object: " + answer);
        }
        JsonNode details = answer.get("details");
        return new ToolResult(MessageJson.userContents(answer.get("content")),
                details == null || details.isNull() ? null : details, answer.path("isError").asBoolean(false));
    }

    /** Answers what the process asks of the session. */
    private final class Peer implements JsonRpcConnection.Handler {

        @Override
        public JsonNode request(String method, JsonNode params) {
            ExtensionContext ctx = context;
            if (ctx == null) {
                throw new JsonRpcConnection.RemoteException(JsonRpcConnection.INTERNAL_ERROR,
                        "No session yet: " + method + " works once piji has called the extension");
            }
            return switch (method) {
                case "context/get" -> contextJson(ctx);
                case "sendUserMessage" -> {
                    ctx.sendUserMessage(text(params, "text"));
                    yield NODES.nullNode();
                }
                case "abort" -> {
                    ctx.abort();
                    yield NODES.nullNode();
                }
                case "notify" -> {
                    ctx.notify(text(params, "message"));
                    yield NODES.nullNode();
                }
                default -> throw new JsonRpcConnection.RemoteException(JsonRpcConnection.METHOD_NOT_FOUND,
                        "Method not found: " + method);
            };
        }

        @Override
        public void notification(String method, JsonNode params) {
            if (method.equals("tool/update")) {
                ToolContext ctx = runningTools.get(params.path("toolCallId").asString(""));
                if (ctx != null) {
                    ctx.update(toolResult(params.path("partial")));
                }
            }
        }
    }

    private static ObjectNode contextJson(ExtensionContext ctx) {
        ObjectNode node = NODES.objectNode().put("cwd", ctx.cwd().toString());
        node.putObject("model").put("provider", ctx.model().provider()).put("id", ctx.model().id());
        node.put("thinkingLevel", ctx.thinkingLevel().name().toLowerCase(Locale.ROOT));
        node.put("isIdle", ctx.isIdle());
        return node;
    }

    private static String text(JsonNode params, String field) {
        JsonNode value = params.path(field);
        if (!value.isString()) {
            throw new JsonRpcConnection.RemoteException(JsonRpcConnection.INVALID_PARAMS,
                    "Invalid params: " + field + " must be a string");
        }
        return value.asString();
    }

    private synchronized JsonRpcConnection rpc() {
        JsonRpcConnection rpc = connection;
        if (rpc == null) {
            throw new IllegalStateException(name() + " is not running");
        }
        return rpc;
    }

    private static JsonNode await(JsonRpcConnection.Call call) throws Exception {
        try {
            return call.result().get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    private static JsonNode awaitUnchecked(JsonRpcConnection.Call call) {
        try {
            return await(call);
        } catch (RuntimeException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private void drainStderr(Process started) {
        Thread thread = new Thread(() -> {
            try (var reader = new BufferedReader(
                    new InputStreamReader(started.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (stderr) {
                        if (stderr.size() == STDERR_LINES) {
                            stderr.removeFirst();
                        }
                        stderr.addLast(line);
                    }
                }
            } catch (IOException e) {
                // The process is gone.
            }
        }, "piji-extension-stderr");
        thread.setDaemon(true);
        thread.start();
    }

    private String exitMessage() {
        Process started = process;
        String status = "stopped";
        if (started != null) {
            try {
                if (started.waitFor(1, TimeUnit.SECONDS)) {
                    status = "exited with code " + started.exitValue();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        String tail;
        synchronized (stderr) {
            tail = String.join("\n", stderr);
        }
        return "Extension process " + status + (tail.isEmpty() ? "" : "; its last output:\n" + tail);
    }

    private void stop() {
        JsonRpcConnection rpc = connection;
        Process started = process;
        if (rpc != null && !rpc.isClosed()) {
            try {
                rpc.notify("shutdown", NODES.objectNode());
            } catch (RuntimeException e) {
                // Already gone.
            }
            rpc.close();
        }
        if (started == null) {
            return;
        }
        try {
            if (!started.waitFor(SHUTDOWN_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                started.destroy();
                if (!started.waitFor(SHUTDOWN_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                    started.destroyForcibly();
                }
            }
        } catch (InterruptedException e) {
            started.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static String causeMessage(ExecutionException e) {
        Throwable cause = e.getCause() == null ? e : e.getCause();
        return cause.getMessage() == null ? cause.toString() : cause.getMessage();
    }
}
