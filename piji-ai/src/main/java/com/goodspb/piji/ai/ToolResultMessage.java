package com.goodspb.piji.ai;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * The result of one tool call, sent back to the model.
 *
 * @param toolCallId the id of the {@link ToolCall} this result answers
 * @param toolName the name of the tool that ran
 * @param content text and image blocks the model sees
 * @param details structured data for the UI and the session record; never sent to the model
 * @param isError whether the call failed; the model then reads {@code content} as an error
 * @param timestamp when the result was created
 */
public record ToolResultMessage(
        String toolCallId,
        String toolName,
        List<UserContent> content,
        @Nullable JsonNode details,
        boolean isError,
        Instant timestamp)
        implements Message {

    /**
     * Copies the content into an unmodifiable list.
     *
     * @param toolCallId the answered call id
     * @param toolName the tool name
     * @param content blocks the model sees
     * @param details UI-only data, if any
     * @param isError whether the call failed
     * @param timestamp creation time
     */
    public ToolResultMessage {
        content = List.copyOf(content);
    }
}
