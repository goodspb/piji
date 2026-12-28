package com.goodspb.piji.agent;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.schema.SchemaValidator;
import com.goodspb.piji.ai.schema.ValidationError;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

/**
 * Runs the tool calls of one assistant message, one after another. Every call gets a result, failures
 * included, so the transcript stays valid.
 */
final class ToolRunner {

    static final String ABORTED = "Operation aborted";

    private final AgentOptions options;
    private final CancellationToken cancel;
    private final Consumer<AgentEvent> emit;

    ToolRunner(AgentOptions options, CancellationToken cancel, Consumer<AgentEvent> emit) {
        this.options = options;
        this.cancel = cancel;
        this.emit = emit;
    }

    /**
     * Runs every tool call of a message in order.
     *
     * @param message the assistant message holding the calls
     * @param tools the tools to resolve the calls against
     * @param context returns the current transcript and tools, for the hooks
     * @return one result message per call, in call order
     */
    List<ToolResultMessage> runAll(AssistantMessage message, List<AgentTool> tools, Supplier<AgentContext> context) {
        var results = new ArrayList<ToolResultMessage>();
        for (ToolCall call : message.toolCalls()) {
            emit.accept(new AgentEvent.ToolExecutionStart(call.id(), call.name(), call.arguments()));
            ToolResult result = run(message, call, tools, context);
            results.add(finish(call, result));
        }
        return List.copyOf(results);
    }

    /**
     * Fails every tool call of a message that hit the output token limit: its arguments may be cut off.
     *
     * @param message the truncated assistant message
     * @return one error result message per call, in call order
     */
    List<ToolResultMessage> failTruncated(AssistantMessage message) {
        var results = new ArrayList<ToolResultMessage>();
        for (ToolCall call : message.toolCalls()) {
            emit.accept(new AgentEvent.ToolExecutionStart(call.id(), call.name(), call.arguments()));
            results.add(finish(call, ToolResult.error("Tool call \"" + call.name()
                    + "\" was not executed: the response hit the output token limit, so its arguments may be"
                    + " truncated. Re-issue the tool call with complete arguments.")));
        }
        return List.copyOf(results);
    }

    private ToolResult run(
            AssistantMessage message, ToolCall call, List<AgentTool> tools, Supplier<AgentContext> context) {
        if (cancel.isCancelled()) {
            return ToolResult.error(ABORTED);
        }
        AgentTool tool = tools.stream().filter(t -> t.name().equals(call.name())).findFirst().orElse(null);
        if (tool == null) {
            return ToolResult.error("Tool " + call.name() + " not found");
        }
        JsonNode args;
        try {
            args = validate(tool, call);
            var decision = options.beforeToolCall().decide(new BeforeToolCall.Call(message, call, args, context.get()));
            if (cancel.isCancelled()) {
                return ToolResult.error(ABORTED);
            }
            if (decision instanceof BeforeToolCall.Decision.Block(String reason)) {
                return ToolResult.error(reason.isBlank() ? "Tool execution was blocked" : reason);
            }
        } catch (InvalidArgumentsException e) {
            return ToolResult.error(e.getMessage());
        } catch (RuntimeException e) {
            return ToolResult.error(describe(e));
        }
        ToolResult result = execute(tool, call, args);
        return after(message, call, args, result, context);
    }

    private ToolResult execute(AgentTool tool, ToolCall call, JsonNode args) {
        var running = new RunningTool(call, cancel, options.cwd(), emit);
        try {
            return tool.execute(call.id(), args, running);
        } catch (Exception e) {
            return ToolResult.error(cancel.isCancelled() && e instanceof InterruptedException ? ABORTED : describe(e));
        } finally {
            running.done();
        }
    }

    private ToolResult after(
            AssistantMessage message, ToolCall call, JsonNode args, ToolResult result, Supplier<AgentContext> context) {
        try {
            var replacement =
                    options.afterToolCall().after(new AfterToolCall.Call(message, call, args, result, context.get()));
            return replacement == null ? result : replacement.applyTo(result);
        } catch (RuntimeException e) {
            return ToolResult.error(describe(e));
        }
    }

    private ToolResultMessage finish(ToolCall call, ToolResult result) {
        emit.accept(new AgentEvent.ToolExecutionEnd(call.id(), call.name(), result, result.isError()));
        var message = new ToolResultMessage(
                call.id(), call.name(), result.content(), result.details(), result.isError(), Instant.now());
        AgentMessage wrapped = AgentMessage.of(message);
        emit.accept(new AgentEvent.MessageStart(wrapped));
        emit.accept(new AgentEvent.MessageEnd(wrapped));
        return message;
    }

    /** Prepares, validates and coerces the arguments; the messages match Pi's {@code validateToolArguments}. */
    private static JsonNode validate(AgentTool tool, ToolCall call) {
        if (call.argumentsError() != null) {
            throw new InvalidArgumentsException(
                    "Invalid arguments for tool \"" + call.name() + "\": " + call.argumentsError());
        }
        var validation = SchemaValidator.parse(tool.parameters(), tool.prepareArguments(call.arguments()));
        if (validation.ok()) {
            return validation.value();
        }
        String errors = validation.errors().stream()
                .map(ValidationError::toString)
                .collect(Collectors.joining("\n  - ", "  - ", ""));
        throw new InvalidArgumentsException("Validation failed for tool \"" + call.name() + "\":\n" + errors
                + "\n\nReceived arguments:\n" + call.arguments().toPrettyString());
    }

    /**
     * Describes an exception for the model.
     *
     * @param e the exception
     * @return its message, or its class name when it has none
     */
    static String describe(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /** Arguments that failed validation; its message is the tool result. */
    private static final class InvalidArgumentsException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidArgumentsException(String message) {
            super(message);
        }
    }

    /** The context of one executing tool; updates after the tool returned are dropped. */
    private static final class RunningTool implements ToolContext {
        private final ToolCall call;
        private final CancellationToken cancel;
        private final Path cwd;
        private final Consumer<AgentEvent> emit;
        private final AtomicBoolean accepting = new AtomicBoolean(true);

        RunningTool(ToolCall call, CancellationToken cancel, Path cwd, Consumer<AgentEvent> emit) {
            this.call = call;
            this.cancel = cancel;
            this.cwd = cwd;
            this.emit = emit;
        }

        @Override
        public CancellationToken cancel() {
            return cancel;
        }

        @Override
        public void update(ToolResult partial) {
            if (accepting.get()) {
                emit.accept(new AgentEvent.ToolExecutionUpdate(call.id(), call.name(), partial));
            }
        }

        @Override
        public Path cwd() {
            return cwd;
        }

        void done() {
            accepting.set(false);
        }
    }
}
