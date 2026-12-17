package com.goodspb.piji.ai;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A response from the model.
 *
 * <p>Failures are values, not exceptions: a failed or cancelled request still yields an assistant message,
 * with {@link StopReason#ERROR} or {@link StopReason#ABORTED}, an {@code errorMessage}, and whatever content
 * arrived before the failure.
 *
 * @param content text, thinking and tool call blocks, in the order the model produced them
 * @param api the API that produced the response
 * @param provider the provider id, such as {@code anthropic}
 * @param model the model id
 * @param usage token counts and cost
 * @param stopReason why the response ended
 * @param errorMessage the failure description when {@code stopReason} is {@code ERROR} or {@code ABORTED}
 * @param timestamp when the request started
 */
public record AssistantMessage(
        List<AssistantContent> content,
        Api api,
        String provider,
        String model,
        Usage usage,
        StopReason stopReason,
        @Nullable String errorMessage,
        Instant timestamp)
        implements Message {

    /**
     * Copies the content into an unmodifiable list.
     *
     * @param content response blocks
     * @param api the API
     * @param provider the provider id
     * @param model the model id
     * @param usage token counts and cost
     * @param stopReason why the response ended
     * @param errorMessage the failure description, if any
     * @param timestamp when the request started
     */
    public AssistantMessage {
        content = List.copyOf(content);
    }

    /**
     * Returns the text blocks joined by newlines; thinking and tool calls are left out.
     *
     * @return the response text, possibly empty
     */
    public String text() {
        var parts = new ArrayList<String>();
        for (AssistantContent block : content) {
            if (block instanceof TextContent text) {
                parts.add(text.text());
            }
        }
        return String.join("\n", parts);
    }

    /**
     * Returns the tool calls in the order the model made them.
     *
     * @return the tool calls, possibly empty
     */
    public List<ToolCall> toolCalls() {
        var calls = new ArrayList<ToolCall>();
        for (AssistantContent block : content) {
            if (block instanceof ToolCall call) {
                calls.add(call);
            }
        }
        return List.copyOf(calls);
    }
}
