package com.goodspb.piji.ai;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/**
 * A request from the model to call a tool.
 *
 * <p>The arguments node is shared, not copied: treat it as read-only.
 *
 * @param id the provider-assigned call id that the matching tool result refers to
 * @param name the tool name
 * @param arguments the parsed arguments; empty when {@code argumentsError} is set
 * @param argumentsError set when the model's arguments text was not a valid JSON object; describes the
 *     problem and includes the text the model sent, so argument validation can report it back
 */
public record ToolCall(String id, String name, ObjectNode arguments, @Nullable String argumentsError)
        implements AssistantContent {

    /**
     * Creates a tool call with valid arguments.
     *
     * @param id the call id
     * @param name the tool name
     * @param arguments the parsed arguments
     * @return the tool call
     */
    public static ToolCall of(String id, String name, ObjectNode arguments) {
        return new ToolCall(id, name, arguments, null);
    }
}
