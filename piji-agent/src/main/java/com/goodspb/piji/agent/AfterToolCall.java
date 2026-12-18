package com.goodspb.piji.agent;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.UserContent;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Inspects or changes a tool's result after it ran. Must not throw; a hook that throws ends the turn with an
 * error.
 */
@FunctionalInterface
public interface AfterToolCall {

    /** Keeps every result as it is. */
    AfterToolCall KEEP = call -> null;

    /**
     * Looks at one result.
     *
     * @param call the call, its result and what surrounds it
     * @return {@code null} to keep the result, or the fields to replace
     */
    @Nullable Replacement after(Call call);

    /**
     * A tool call that ran.
     *
     * @param assistantMessage the message that asked for the call
     * @param toolCall the call as the model sent it
     * @param args the validated arguments
     * @param result the result the tool returned
     * @param context the transcript and tools at this point
     */
    record Call(
            AssistantMessage assistantMessage,
            ToolCall toolCall,
            JsonNode args,
            ToolResult result,
            AgentContext context) {}

    /**
     * Fields to replace in a result; {@code null} fields keep the original value. Each field is replaced whole.
     *
     * @param content the new content, or {@code null} to keep it
     * @param details the new details, or {@code null} to keep them
     * @param isError the new error flag, or {@code null} to keep it
     */
    record Replacement(@Nullable List<UserContent> content, @Nullable JsonNode details, @Nullable Boolean isError) {

        /**
         * Copies the content, if any, into an unmodifiable list.
         *
         * @param content the new content, or {@code null}
         * @param details the new details, or {@code null}
         * @param isError the new error flag, or {@code null}
         */
        public Replacement {
            content = content == null ? null : List.copyOf(content);
        }

        /**
         * Applies the replacements to a result.
         *
         * @param result the original result
         * @return the result with the given fields replaced
         */
        public ToolResult applyTo(ToolResult result) {
            return new ToolResult(
                    content == null ? result.content() : content,
                    details == null ? result.details() : details,
                    isError == null ? result.isError() : isError);
        }
    }
}
