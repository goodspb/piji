package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.Subscription;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.BashResult;
import com.goodspb.piji.coding.session.AgentEventJson;
import com.goodspb.piji.coding.session.CodingMessageJson;
import com.goodspb.piji.coding.session.SessionManager;
import com.goodspb.piji.session.compaction.CompactionResult;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code --mode rpc}, a port of the core of Pi's {@code runRpcMode}: commands arrive on stdin as strict JSONL,
 * and stdout carries one record per line, either a response to a command or a session event in the format of
 * {@code --mode json}. Diagnostics go to stderr. Closing stdin ends the mode once the work in progress is done.
 *
 * <p>A response repeats the command's {@code id} when it has one. Commands are handled in order on the reading
 * thread; {@code prompt} answers once the run has started, while {@code compact} and {@code bash} answer when
 * they end, so other commands, such as {@code abort} and {@code abort_bash}, are handled meanwhile.
 */
final class RpcMode {

    /** Pi's error for a prompt sent during a run without saying how to queue it. */
    static final String BUSY = "Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') "
            + "to queue the message.";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final InteractiveMode.SessionFactory factory;
    private final List<Model> models;
    private final Path sessionDir;
    private final InputStream in;
    private final PrintStream out;
    private final PrintStream err;
    private final ExtensionOutput extensionOutput;

    /** Commands still answering after the reading thread moved on. */
    private final List<CompletableFuture<?>> pending = new CopyOnWriteArrayList<>();

    private volatile AgentSession session;
    /** Events held while a prompt is accepted; guarded by {@code out}. */
    private @Nullable List<ObjectNode> heldEvents;
    private final List<Subscription> subscriptions = new ArrayList<>();

    /**
     * Creates the mode.
     *
     * @param session the session to start with
     * @param factory creates the session of {@code new_session}
     * @param models the models {@code set_model} may choose: those whose provider has credentials
     * @param sessionDir where new sessions are saved
     * @param in the commands
     * @param out the responses and events
     * @param err diagnostics
     * @param extensionOutput where extensions' notifications and errors go; redirected to events
     */
    RpcMode(AgentSession session, InteractiveMode.SessionFactory factory, List<Model> models, Path sessionDir,
            InputStream in, PrintStream out, PrintStream err, ExtensionOutput extensionOutput) {
        this.session = session;
        this.factory = factory;
        this.models = List.copyOf(models);
        this.sessionDir = sessionDir;
        this.in = in;
        this.out = out;
        this.err = err;
        this.extensionOutput = extensionOutput;
    }

    /**
     * Handles commands until stdin closes, then waits for the run and the commands in progress.
     *
     * @return the exit code
     */
    int run() {
        // Pi's RPC extension UI: notify is a fire-and-forget request, and failures are extension_error events.
        extensionOutput.redirect(
                message -> writeEvent(NODES.objectNode().put("type", "extension_ui_request")
                        .put("id", UUID.randomUUID().toString()).put("method", "notify").put("message", message)
                        .put("notifyType", "info")),
                error -> writeEvent(NODES.objectNode().put("type", "extension_error")
                        .put("extension", error.extension()).put("event", error.where())
                        .put("error", error.error().getMessage() == null ? error.error().toString()
                                : error.error().getMessage())));
        bind(session);
        var reader = new JsonlReader(new BufferedInputStream(in));
        try {
            for (String line = reader.next(); line != null; line = reader.next()) {
                handleLine(line);
            }
        } catch (IOException e) {
            err.println("Error: could not read commands: " + e.getMessage());
        }
        pending.forEach(future -> future.handle((result, error) -> null).join());
        session.waitForIdle();
        unbind();
        out.flush();
        return Cli.EXIT_OK;
    }

    // ---- input ---------------------------------------------------------------------------------------

    private void handleLine(String line) {
        JsonNode command;
        try {
            command = JSON.readTree(line);
        } catch (JacksonException e) {
            write(error(null, "parse", "Failed to parse command: " + e.getOriginalMessage()));
            return;
        }
        @Nullable String id = command.path("id").isString() ? command.path("id").asString() : null;
        String type = command.path("type").asString("");
        try {
            @Nullable ObjectNode response = handle(command, id, type);
            if (response != null) {
                write(response);
            }
        } catch (CommandException | IllegalArgumentException | IllegalStateException e) {
            write(error(id, type, e.getMessage()));
        } catch (RuntimeException e) {
            write(error(id, type, e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    /** Handles one command; returns its response, or {@code null} when the response is written later. */
    private @Nullable ObjectNode handle(JsonNode command, @Nullable String id, String type) {
        return switch (type) {
            case "prompt" -> prompt(command, id);
            case "steer" -> queue(command, id, type, false);
            case "follow_up" -> queue(command, id, type, true);
            case "abort" -> {
                session.abort();
                session.waitForIdle();
                yield success(id, type);
            }
            case "new_session" -> newSession(command, id);
            case "get_state" -> success(id, type).set("data", state());
            case "get_commands" -> success(id, type).set("data", NODES.objectNode().set("commands", commands()));
            case "get_messages" -> {
                ArrayNode messages = NODES.arrayNode();
                session.state().messages().forEach(message -> messages.add(CodingMessageJson.encode(message)));
                ObjectNode data = NODES.objectNode();
                data.set("messages", messages);
                yield success(id, type).set("data", data);
            }
            case "set_model" -> setModel(command, id);
            case "set_thinking_level" -> {
                session.setThinkingLevel(thinkingLevel(text(command, "level")));
                yield success(id, type);
            }
            case "compact" -> compact(command, id);
            case "bash" -> bash(command, id);
            case "abort_bash" -> {
                session.abortBash();
                yield success(id, type);
            }
            default -> error(id, type, "Unknown command: " + type);
        };
    }

    // ---- commands ------------------------------------------------------------------------------------

    /** Pi's {@code get_commands}: the extension commands, then the prompts, then the skills. */
    private ArrayNode commands() {
        ArrayNode commands = NODES.arrayNode();
        session.extensionCommands().forEach(command -> commands.add(NODES.objectNode()
                .put("name", command.name()).put("description", command.description()).put("source", "extension")));
        session.prompts().forEach(prompt -> commands.add(NODES.objectNode()
                .put("name", prompt.name()).put("description", prompt.description()).put("source", "prompt")));
        session.skills().forEach(skill -> commands.add(NODES.objectNode()
                .put("name", "skill:" + skill.name()).put("description", skill.description())
                .put("source", "skill")));
        return commands;
    }

    /**
     * Starts a run, or queues the message when one is active and the command says how; answers with Pi's
     * disposition once the prompt is accepted. A failure after that shows in the events.
     */
    private @Nullable ObjectNode prompt(JsonNode command, @Nullable String id) {
        String message = text(command, "message");
        List<ImageContent> images = images(command);
        if (session.isExtensionCommand(message)) {
            // As Pi, an extension command runs at once, even during a run, and answers once it returns.
            session.prompt(message, images);
            return disposition(id, "prompt", "handled");
        }
        if (session.state().isStreaming() || session.isCompacting()) {
            String behavior = command.path("streamingBehavior").asString("");
            switch (behavior) {
                case "steer" -> enqueue(message, images, false);
                case "followUp" -> enqueue(message, images, true);
                default -> throw new CommandException(BUSY);
            }
            return disposition(id, "prompt", "queued");
        }
        // As Pi, the response comes before the run's first event.
        holdEvents();
        try {
            CompletableFuture<Void> run = session.prompt(message, images);
            if (run.isCompletedExceptionally()) {
                throw new CommandException(failure(run));
            }
            run.whenComplete((ignored, failure) -> {
                if (failure != null) {
                    err.println("Error: " + cause(failure).getMessage());
                }
            });
            releaseEvents(disposition(id, "prompt", "started"));
            return null;
        } finally {
            releaseEvents(null);
        }
    }

    private ObjectNode queue(JsonNode command, @Nullable String id, String type, boolean followUp) {
        enqueue(text(command, "message"), images(command), followUp);
        return disposition(id, type, "queued");
    }

    private void enqueue(String message, List<ImageContent> images, boolean followUp) {
        if (!images.isEmpty()) {
            throw new CommandException("Images can only be sent with a prompt that starts a run");
        }
        if (followUp) {
            session.followUp(message);
        } else {
            session.steer(message);
        }
    }

    /** Pi's {@code new_session}: an empty session saved like the current one, optionally naming a parent. */
    private ObjectNode newSession(JsonNode command, @Nullable String id) {
        AgentSession current = session;
        current.abortBash();
        current.abort();
        current.waitForIdle();
        SessionManager sessions = current.sessionManager();
        Path cwd = Path.of(sessions.cwd());
        SessionManager next = sessions.isPersisted() ? SessionManager.create(cwd, sessionDir)
                : SessionManager.inMemory(cwd);
        String parent = command.path("parentSession").asString("");
        if (!parent.isEmpty()) {
            next.newSession(parent);
        }
        AgentSession created;
        try {
            created = factory.create(next);
        } catch (CliArgs.UsageException | ModelSelection.SelectionException e) {
            throw new CommandException(e.getMessage());
        }
        unbind();
        session = created;
        bind(created);
        return success(id, "new_session").set("data", NODES.objectNode().put("cancelled", false));
    }

    private ObjectNode setModel(JsonNode command, @Nullable String id) {
        String provider = text(command, "provider");
        String modelId = text(command, "modelId");
        Model model = models.stream()
                .filter(m -> m.provider().equals(provider) && m.id().equals(modelId))
                .findFirst()
                .orElseThrow(() -> new CommandException("Model not found: " + provider + "/" + modelId));
        session.setModel(model);
        return success(id, "set_model").set("data", model(model));
    }

    /** Runs the compaction off the reading thread, so {@code abort} can still stop it. */
    private @Nullable ObjectNode compact(JsonNode command, @Nullable String id) {
        String instructions = command.path("customInstructions").asString("");
        AgentSession current = session;
        var future = CompletableFuture.runAsync(() -> {
            try {
                CompactionResult result = current.compact(instructions.isEmpty() ? null : instructions);
                write(success(id, "compact").set("data", AgentEventJson.compactionResult(result)));
            } catch (RuntimeException e) {
                write(error(id, "compact", e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }, runnable -> Thread.ofVirtual().name("piji-rpc-compact").start(runnable));
        pending.add(future);
        return null;
    }

    /**
     * Pi's {@code bash}: runs the command on a thread of its own, streaming {@code bash_execution_update} events,
     * and answers with the result when it ends, so {@code abort_bash} can be handled meanwhile.
     */
    private @Nullable ObjectNode bash(JsonNode command, @Nullable String id) {
        String shellCommand = text(command, "command");
        boolean excludeFromContext = command.path("excludeFromContext").asBoolean(false);
        AgentSession current = session;
        var future = CompletableFuture.runAsync(() -> {
            try {
                BashResult result = current.executeBash(shellCommand, excludeFromContext,
                        delta -> writeEvent(bashUpdate(id, delta)));
                write(success(id, "bash").set("data", bashResult(result)));
            } catch (IOException e) {
                write(error(id, "bash", e.getMessage() == null ? e.toString() : e.getMessage()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                write(error(id, "bash", "Interrupted"));
            } catch (RuntimeException e) {
                write(error(id, "bash", e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }, runnable -> Thread.ofVirtual().name("piji-rpc-bash").start(runnable));
        pending.add(future);
        return null;
    }

    private static ObjectNode bashUpdate(@Nullable String id, String delta) {
        ObjectNode node = NODES.objectNode().put("type", "bash_execution_update");
        if (id != null) {
            node.put("id", id);
        }
        return node.put("delta", delta);
    }

    private static ObjectNode bashResult(BashResult result) {
        ObjectNode node = NODES.objectNode().put("output", result.output());
        if (result.exitCode() != null) {
            node.put("exitCode", result.exitCode());
        }
        node.put("cancelled", result.cancelled()).put("truncated", result.truncated());
        if (result.fullOutputPath() != null) {
            node.put("fullOutputPath", result.fullOutputPath());
        }
        if (result.fullOutputError() != null) {
            node.put("fullOutputError", result.fullOutputError());
        }
        return node;
    }

    // ---- state ---------------------------------------------------------------------------------------

    /** Pi's {@code RpcSessionState}, without the queue modes, session name and auto-compaction switch. */
    private ObjectNode state() {
        var state = session.state();
        ObjectNode node = NODES.objectNode();
        node.set("model", model(state.model()));
        node.put("thinkingLevel", state.thinking().name().toLowerCase(Locale.ROOT));
        node.put("isStreaming", state.isStreaming());
        node.put("isCompacting", session.isCompacting());
        Path file = session.sessionManager().sessionFile();
        if (file != null) {
            node.put("sessionFile", file.toString());
        }
        node.put("sessionId", session.sessionManager().sessionId());
        node.put("messageCount", state.messages().size());
        node.put("pendingMessageCount", session.agent().queuedMessageCount());
        return node;
    }

    /** A model in Pi's shape. */
    static ObjectNode model(Model model) {
        ObjectNode node = NODES.objectNode()
                .put("id", model.id())
                .put("name", model.name())
                .put("api", model.api().id())
                .put("provider", model.provider())
                .put("baseUrl", model.baseUrl())
                .put("reasoning", model.reasoning());
        ArrayNode input = node.putArray("input");
        for (InputType type : InputType.values()) {
            if (model.input().contains(type)) {
                input.add(type.name().toLowerCase(Locale.ROOT));
            }
        }
        node.putObject("cost")
                .put("input", model.cost().input())
                .put("output", model.cost().output())
                .put("cacheRead", model.cost().cacheRead())
                .put("cacheWrite", model.cost().cacheWrite());
        node.put("contextWindow", model.contextWindow());
        node.put("maxTokens", model.maxTokens());
        return node;
    }

    // ---- fields --------------------------------------------------------------------------------------

    private static String text(JsonNode command, String field) {
        JsonNode value = command.path(field);
        if (!value.isString()) {
            throw new CommandException("Missing string field: " + field);
        }
        return value.asString();
    }

    private static List<ImageContent> images(JsonNode command) {
        JsonNode images = command.path("images");
        if (images.isMissingNode() || images.isNull()) {
            return List.of();
        }
        if (!images.isArray()) {
            throw new CommandException("images must be an array");
        }
        var result = new ArrayList<ImageContent>();
        for (JsonNode image : images) {
            if (!image.path("data").isString() || !image.path("mimeType").isString()) {
                throw new CommandException("Each image needs string data and mimeType fields");
            }
            result.add(new ImageContent(image.path("mimeType").asString(), image.path("data").asString()));
        }
        return result;
    }

    private static ThinkingLevel thinkingLevel(String level) {
        for (ThinkingLevel candidate : ThinkingLevel.values()) {
            if (candidate.name().toLowerCase(Locale.ROOT).equals(level)) {
                return candidate;
            }
        }
        throw new CommandException("Invalid thinking level: " + level);
    }

    // ---- output --------------------------------------------------------------------------------------

    private void bind(AgentSession target) {
        subscriptions.add(target.subscribe(event -> writeEvent(AgentEventJson.encode(event))));
        subscriptions.add(target.subscribeCompaction(event -> writeEvent(AgentEventJson.encode(event))));
    }

    private void unbind() {
        subscriptions.forEach(Subscription::close);
        subscriptions.clear();
    }

    /** Writes one record; records from different threads never interleave. */
    private void write(ObjectNode record) {
        synchronized (out) {
            out.print(record.toString());
            out.print('\n');
            out.flush();
        }
    }

    /** Writes an event, or holds it while a prompt's response is still to be written. */
    private void writeEvent(ObjectNode event) {
        synchronized (out) {
            if (heldEvents != null) {
                heldEvents.add(event);
            } else {
                write(event);
            }
        }
    }

    /** Holds events until {@link #releaseEvents}, so a run's first events cannot precede its response. */
    private void holdEvents() {
        synchronized (out) {
            heldEvents = new ArrayList<>();
        }
    }

    /** Writes the response, if any, then the events held since {@link #holdEvents}. */
    private void releaseEvents(@Nullable ObjectNode response) {
        synchronized (out) {
            List<ObjectNode> held = heldEvents;
            heldEvents = null;
            if (response != null) {
                write(response);
            }
            if (held != null) {
                held.forEach(this::write);
            }
        }
    }

    private static ObjectNode success(@Nullable String id, String command) {
        return response(id, command).put("success", true);
    }

    private static ObjectNode disposition(@Nullable String id, String command, String disposition) {
        return success(id, command).set("data", NODES.objectNode().put("disposition", disposition));
    }

    private static ObjectNode error(@Nullable String id, String command, @Nullable String message) {
        return response(id, command).put("success", false).put("error", message == null ? "Unknown error" : message);
    }

    private static ObjectNode response(@Nullable String id, String command) {
        ObjectNode node = NODES.objectNode();
        if (id != null) {
            node.put("id", id);
        }
        return node.put("type", "response").put("command", command);
    }

    private static String failure(CompletableFuture<?> future) {
        try {
            future.join();
            return "Unknown error";
        } catch (CompletionException e) {
            return String.valueOf(cause(e).getMessage());
        }
    }

    private static Throwable cause(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    /** A command that cannot be carried out; its message becomes the error response. */
    private static final class CommandException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CommandException(@Nullable String message) {
            super(message);
        }
    }
}
