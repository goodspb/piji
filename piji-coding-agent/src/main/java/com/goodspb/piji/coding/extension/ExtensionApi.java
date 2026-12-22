package com.goodspb.piji.coding.extension;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentTool;

/**
 * What an extension can register, a subset of Pi's {@code ExtensionAPI}. Handlers run in the order the
 * extensions were added, then in the order they were registered. The methods may be called only while
 * {@link PijiExtension#register} runs; later they throw {@link IllegalStateException}.
 */
public interface ExtensionApi {

    /**
     * Adds a tool. A tool with the name of a built-in tool replaces it, as in Pi; a tool whose name another
     * extension registered first is dropped with an {@link ExtensionError}. A
     * {@link com.goodspb.piji.coding.CodingTool}'s snippet and guidelines appear in the system prompt.
     *
     * @param tool the tool
     */
    void registerTool(AgentTool tool);

    /**
     * Adds a slash command, run with {@link com.goodspb.piji.coding.AgentSession#runExtensionCommand}. A name
     * another extension registered first is dropped with an {@link ExtensionError}.
     *
     * @param name the name, without the slash: letters, digits, {@code -}, {@code _}, {@code :} and {@code .}
     * @param description a line shown in help
     * @param handler runs the command
     * @throws IllegalArgumentException if the name is not valid
     */
    void registerCommand(String name, String description, CommandHandler handler);

    /**
     * Listens to the session's agent events of one type, as Pi's {@code on(event, handler)}. Pass
     * {@code AgentEvent.class} for all of them.
     *
     * @param type the event type, such as {@code AgentEvent.ToolExecutionEnd.class}
     * @param handler called on the agent's thread for each event of the type
     * @param <E> the event type
     */
    <E extends AgentEvent> void on(Class<E> type, EventHandler<? super E> handler);

    /**
     * Inspects each tool call before the tool runs, as Pi's {@code tool_call} event; the first handler that
     * blocks the call stops it. A handler that throws blocks the call, so a failed check fails closed.
     *
     * @param handler decides whether the call runs
     */
    void onToolCall(ToolCallHandler handler);

    /**
     * Inspects each tool result before the model sees it, as Pi's {@code tool_result} event. Each handler sees
     * the result the handlers before it left.
     *
     * @param handler may replace parts of the result
     */
    void onToolResult(ToolResultHandler handler);
}
