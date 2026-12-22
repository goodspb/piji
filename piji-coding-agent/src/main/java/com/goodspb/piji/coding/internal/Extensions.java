package com.goodspb.piji.coding.internal;

import com.goodspb.piji.agent.AfterToolCall;
import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.BeforeToolCall;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.coding.extension.CommandHandler;
import com.goodspb.piji.coding.extension.EventHandler;
import com.goodspb.piji.coding.extension.ExtensionApi;
import com.goodspb.piji.coding.extension.ExtensionCommand;
import com.goodspb.piji.coding.extension.ExtensionContext;
import com.goodspb.piji.coding.extension.ExtensionError;
import com.goodspb.piji.coding.extension.PijiExtension;
import com.goodspb.piji.coding.extension.ToolCallDecision;
import com.goodspb.piji.coding.extension.ToolCallEvent;
import com.goodspb.piji.coding.extension.ToolCallHandler;
import com.goodspb.piji.coding.extension.ToolResultEvent;
import com.goodspb.piji.coding.extension.ToolResultHandler;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The extensions of one session, Pi's {@code ExtensionRunner}: loads them, merges their tools with the
 * built-in ones, and turns their handlers into the agent's hooks. Thread-safe once loaded.
 */
public final class Extensions {

    private static final Pattern COMMAND_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]*");

    private final List<AgentTool> tools;
    private final Map<String, Command> commands;
    private final List<Owned<TypedHandler<?>>> eventHandlers;
    private final List<Owned<ToolCallHandler>> toolCallHandlers;
    private final List<Owned<ToolResultHandler>> toolResultHandlers;
    private final Consumer<ExtensionError> errors;
    private volatile @Nullable ExtensionContext context;

    private record Owned<T>(String extension, T handler) {}

    private record Command(ExtensionCommand info, CommandHandler handler) {}

    private record TypedHandler<E extends AgentEvent>(Class<E> type, EventHandler<? super E> handler) {
        void dispatch(AgentEvent event, ExtensionContext ctx) {
            if (type.isInstance(event)) {
                handler.handle(type.cast(event), ctx);
            }
        }
    }

    private Extensions(List<AgentTool> tools, Map<String, Command> commands,
            List<Owned<TypedHandler<?>>> eventHandlers, List<Owned<ToolCallHandler>> toolCallHandlers,
            List<Owned<ToolResultHandler>> toolResultHandlers, Consumer<ExtensionError> errors) {
        this.tools = List.copyOf(tools);
        this.commands = Collections.unmodifiableMap(new LinkedHashMap<>(commands));
        this.eventHandlers = List.copyOf(eventHandlers);
        this.toolCallHandlers = List.copyOf(toolCallHandlers);
        this.toolResultHandlers = List.copyOf(toolResultHandlers);
        this.errors = errors;
    }

    /**
     * Registers each extension in turn. An extension whose {@code register} throws is skipped whole; a tool
     * or command name an earlier extension took is skipped. Both are reported to {@code errors}.
     *
     * @param extensions the extensions, in order
     * @param builtIns the session's own tools; an extension tool with the same name replaces one
     * @param errors receives what failed
     * @return the loaded extensions
     */
    public static Extensions load(List<PijiExtension> extensions, List<AgentTool> builtIns,
            Consumer<ExtensionError> errors) {
        var tools = new LinkedHashMap<String, AgentTool>();
        builtIns.forEach(tool -> tools.put(tool.name(), tool));
        var toolOwners = new LinkedHashMap<String, String>();
        var commands = new LinkedHashMap<String, Command>();
        var eventHandlers = new ArrayList<Owned<TypedHandler<?>>>();
        var toolCallHandlers = new ArrayList<Owned<ToolCallHandler>>();
        var toolResultHandlers = new ArrayList<Owned<ToolResultHandler>>();
        for (PijiExtension extension : extensions) {
            String name = extension.name();
            var staged = new Registrations();
            try {
                extension.register(staged);
            } catch (RuntimeException | LinkageError e) {
                // A LinkageError: an extension built against classes that are missing.
                errors.accept(new ExtensionError(name, "register", e));
                continue;
            } finally {
                staged.closed = true;
            }
            for (AgentTool tool : staged.tools) {
                String owner = toolOwners.putIfAbsent(tool.name(), name);
                if (owner != null) {
                    errors.accept(new ExtensionError(name, "register", new IllegalArgumentException(
                            "Tool " + tool.name() + " is already registered by " + owner)));
                } else {
                    tools.put(tool.name(), tool);
                }
            }
            for (Command command : staged.commands) {
                Command existing = commands.putIfAbsent(command.info().name(),
                        new Command(new ExtensionCommand(command.info().name(), command.info().description(), name),
                                command.handler()));
                if (existing != null) {
                    errors.accept(new ExtensionError(name, "register", new IllegalArgumentException(
                            "Command /" + command.info().name() + " is already registered by "
                                    + existing.info().extension())));
                }
            }
            staged.events.forEach(handler -> eventHandlers.add(new Owned<>(name, handler)));
            staged.toolCalls.forEach(handler -> toolCallHandlers.add(new Owned<>(name, handler)));
            staged.toolResults.forEach(handler -> toolResultHandlers.add(new Owned<>(name, handler)));
        }
        return new Extensions(new ArrayList<>(tools.values()), commands, eventHandlers, toolCallHandlers,
                toolResultHandlers, errors);
    }

    /** One extension's registrations, kept only if its {@code register} returns. */
    private static final class Registrations implements ExtensionApi {
        private final List<AgentTool> tools = new ArrayList<>();
        private final List<Command> commands = new ArrayList<>();
        private final List<TypedHandler<?>> events = new ArrayList<>();
        private final List<ToolCallHandler> toolCalls = new ArrayList<>();
        private final List<ToolResultHandler> toolResults = new ArrayList<>();
        private boolean closed;

        @Override
        public void registerTool(AgentTool tool) {
            open();
            tools.add(Objects.requireNonNull(tool, "tool"));
        }

        @Override
        public void registerCommand(String name, String description, CommandHandler handler) {
            open();
            if (!COMMAND_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Invalid command name: " + name);
            }
            commands.add(new Command(new ExtensionCommand(name, Objects.requireNonNull(description, "description"),
                    ""), Objects.requireNonNull(handler, "handler")));
        }

        @Override
        public <E extends AgentEvent> void on(Class<E> type, EventHandler<? super E> handler) {
            open();
            events.add(new TypedHandler<>(Objects.requireNonNull(type, "type"),
                    Objects.requireNonNull(handler, "handler")));
        }

        @Override
        public void onToolCall(ToolCallHandler handler) {
            open();
            toolCalls.add(Objects.requireNonNull(handler, "handler"));
        }

        @Override
        public void onToolResult(ToolResultHandler handler) {
            open();
            toolResults.add(Objects.requireNonNull(handler, "handler"));
        }

        private void open() {
            if (closed) {
                throw new IllegalStateException("Extensions can register only while register() runs");
            }
        }
    }

    /**
     * Returns the session's tools: the built-in ones, some replaced, then the extensions' new ones.
     *
     * @return the tools
     */
    public List<AgentTool> tools() {
        return tools;
    }

    /**
     * Returns the registered commands, in registration order.
     *
     * @return the commands
     */
    public List<ExtensionCommand> commands() {
        return commands.values().stream().map(Command::info).toList();
    }

    /**
     * Sets the context handlers receive; called once the session exists, before it runs.
     *
     * @param ctx the context
     */
    public void bind(ExtensionContext ctx) {
        this.context = ctx;
    }

    /**
     * Wraps a tool-call hook: the given hook decides first, then the extensions.
     *
     * @param inner the session's own hook
     * @return the combined hook
     */
    public BeforeToolCall beforeToolCall(BeforeToolCall inner) {
        if (toolCallHandlers.isEmpty()) {
            return inner;
        }
        return call -> {
            BeforeToolCall.Decision decision = inner.decide(call);
            if (decision instanceof BeforeToolCall.Decision.Block) {
                return decision;
            }
            ExtensionContext ctx = context();
            for (Owned<ToolCallHandler> owned : toolCallHandlers) {
                var event = new ToolCallEvent(call.toolCall().id(), call.toolCall().name(), call.args().deepCopy());
                ToolCallDecision result;
                try {
                    result = owned.handler().onToolCall(event, ctx);
                } catch (RuntimeException e) {
                    var error = new ExtensionError(owned.extension(), "tool_call", e);
                    errors.accept(error);
                    return new BeforeToolCall.Decision.Block(error.message());
                }
                if (result instanceof ToolCallDecision.Block(String reason)) {
                    return new BeforeToolCall.Decision.Block(reason);
                }
            }
            return BeforeToolCall.Decision.ALLOW;
        };
    }

    /**
     * Wraps a tool-result hook: the given hook first, then each extension on the result so far.
     *
     * @param inner the session's own hook
     * @return the combined hook
     */
    public AfterToolCall afterToolCall(AfterToolCall inner) {
        if (toolResultHandlers.isEmpty()) {
            return inner;
        }
        return call -> {
            AfterToolCall.Replacement first = inner.after(call);
            ToolResult original = call.result();
            ToolResult result = first == null ? original : first.applyTo(original);
            ExtensionContext ctx = context();
            for (Owned<ToolResultHandler> owned : toolResultHandlers) {
                var event = new ToolResultEvent(call.toolCall().id(), call.toolCall().name(), call.args().deepCopy(),
                        result);
                try {
                    AfterToolCall.Replacement replacement = owned.handler().onToolResult(event, ctx);
                    if (replacement != null) {
                        result = replacement.applyTo(result);
                    }
                } catch (RuntimeException e) {
                    errors.accept(new ExtensionError(owned.extension(), "tool_result", e));
                }
            }
            return result.equals(original) ? null
                    : new AfterToolCall.Replacement(result.content(), result.details(), result.isError());
        };
    }

    /**
     * Hands an agent event to the handlers of its type; a handler that throws is reported and the rest still
     * run.
     *
     * @param event the event
     */
    public void onEvent(AgentEvent event) {
        if (eventHandlers.isEmpty()) {
            return;
        }
        ExtensionContext ctx = context();
        for (Owned<TypedHandler<?>> owned : eventHandlers) {
            try {
                owned.handler().dispatch(event, ctx);
            } catch (RuntimeException e) {
                errors.accept(new ExtensionError(owned.extension(), "event " + event.getClass().getSimpleName(), e));
            }
        }
    }

    /**
     * Returns whether a command has the name.
     *
     * @param name the name, without the slash
     * @return whether an extension registered it
     */
    public boolean hasCommand(String name) {
        return commands.containsKey(name);
    }

    /**
     * Runs a command on the calling thread; a command that throws is reported.
     *
     * @param name the name, without the slash
     * @param args the text after the name
     * @return whether a command has the name
     */
    public boolean runCommand(String name, String args) {
        Optional<Command> command = Optional.ofNullable(commands.get(name));
        if (command.isEmpty()) {
            return false;
        }
        try {
            command.get().handler().run(args.strip(), context());
        } catch (Exception e) {
            errors.accept(new ExtensionError(command.get().info().extension(), "command /" + name, e));
        }
        return true;
    }

    private ExtensionContext context() {
        ExtensionContext ctx = context;
        if (ctx == null) {
            throw new IllegalStateException("The extensions' session is not ready");
        }
        return ctx;
    }
}
