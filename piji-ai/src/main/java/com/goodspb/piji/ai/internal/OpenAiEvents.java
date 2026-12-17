package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.internal.SseReader.SseEvent;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Turns the chunks of an OpenAI-compatible Chat Completions stream into {@link AssistantStream} calls,
 * following pi's {@code openai-completions.ts}. One instance handles one response.
 *
 * <p>A response has at most one thinking block and one text block, each opened by its first delta and kept
 * open until the end, plus one block per tool call. Reasoning is read from whichever of
 * {@link OpenAiRequest#REASONING_FIELDS} carries it, and the field name is kept as the block's signature so
 * the reasoning goes back in the same field.
 */
public final class OpenAiEvents implements SseRunner.Handler {

    /** The data of the last event of a stream. */
    private static final String DONE = "[DONE]";

    private final AssistantStream out;
    private final Model model;

    /** Tool call blocks by the stream's tool call index. */
    private final Map<Integer, Integer> toolCalls = new HashMap<>();

    private @Nullable Integer thinkingIndex;
    private @Nullable Integer textIndex;
    private @Nullable StopReason stopReason;
    private @Nullable String errorMessage;
    private boolean finished;

    /**
     * Creates a handler.
     *
     * @param out the stream to feed
     * @param model the requested model, for its prices
     */
    public OpenAiEvents(AssistantStream out, Model model) {
        this.out = out;
        this.model = model;
    }

    /**
     * Handles one server-sent event.
     *
     * @param sse the event
     * @return {@code false} after the closing {@code [DONE]} event, {@code true} otherwise
     * @throws ProviderException if the chunk reports an error or cannot be read
     */
    @Override
    public boolean accept(SseEvent sse) {
        String data = sse.data().strip();
        if (data.equals(DONE)) {
            return false;
        }
        if (data.isEmpty()) {
            return true;
        }
        JsonNode chunk;
        try {
            chunk = Json.MAPPER.readTree(data);
        } catch (JacksonException e) {
            throw new ProviderException("Could not parse chunk: " + e.getOriginalMessage() + "; data=" + data);
        }
        JsonNode error = chunk.path("error");
        if (error.isObject()) {
            // OpenRouter and some proxies report failures inside the stream.
            String message = error.path("message").asString("");
            throw new ProviderException("Stream error: " + (message.isBlank() ? error.toString() : message));
        }
        out.start();
        JsonNode choice = chunk.path("choices").path(0);
        JsonNode usage = chunk.path("usage");
        if (!usage.isObject()) {
            // Moonshot puts usage on the choice.
            usage = choice.path("usage");
        }
        if (usage.isObject()) {
            out.usage(parseUsage(usage));
        }
        if (choice.isMissingNode()) {
            return true;
        }
        String finish = choice.path("finish_reason").asString("");
        if (!finish.isEmpty()) {
            mapFinishReason(finish);
        }
        JsonNode delta = choice.path("delta");
        if (delta.isObject()) {
            // Reasoning first: some proxies send reasoning and answer in one delta, and thinking comes first.
            reasoning(delta);
            String content = delta.path("content").asString("");
            if (!content.isEmpty()) {
                out.textDelta(textIndex(), content);
            }
            for (JsonNode call : delta.path("tool_calls")) {
                toolCall(call);
            }
        }
        return true;
    }

    /**
     * Ends the stream after the last event: done, or an error if no finish reason came or the model stopped
     * with an error.
     *
     * @throws ProviderException if the stream ended without a finish reason
     */
    @Override
    public void finish() {
        if (!finished) {
            throw new ProviderException("Stream ended without finish_reason");
        }
        StopReason reason = stopReason;
        if (reason == StopReason.ERROR || reason == null) {
            String message = errorMessage;
            out.error(StopReason.ERROR, message == null ? "Provider returned an error stop reason" : message);
        } else {
            out.done(reason);
        }
    }

    private void reasoning(JsonNode delta) {
        for (String field : OpenAiRequest.REASONING_FIELDS) {
            String text = delta.path(field).asString("");
            if (!text.isEmpty()) {
                Integer index = thinkingIndex;
                if (index == null) {
                    index = out.thinkingStart();
                    out.thinkingSignature(index, field);
                    thinkingIndex = index;
                }
                out.thinkingDelta(index, text);
                // Only the first field: some endpoints send the same text in two of them.
                return;
            }
        }
    }

    private int textIndex() {
        Integer index = textIndex;
        if (index == null) {
            index = out.textStart();
            textIndex = index;
        }
        return index;
    }

    private void toolCall(JsonNode call) {
        int streamIndex = call.path("index").asInt(toolCalls.size());
        JsonNode function = call.path("function");
        Integer index = toolCalls.get(streamIndex);
        if (index == null) {
            index = out.toolCallStart(call.path("id").asString(""), function.path("name").asString(""));
            toolCalls.put(streamIndex, index);
        }
        String arguments = function.path("arguments").asString("");
        if (!arguments.isEmpty()) {
            out.toolCallDelta(index, arguments);
        }
    }

    private void mapFinishReason(String reason) {
        finished = true;
        switch (reason) {
            case "stop", "end" -> stopReason = StopReason.STOP;
            case "length" -> stopReason = StopReason.LENGTH;
            case "tool_calls", "function_call" -> stopReason = StopReason.TOOL_USE;
            default -> {
                stopReason = StopReason.ERROR;
                errorMessage = "Provider finish_reason: " + reason;
            }
        }
    }

    /**
     * Reads usage. Cached prompt tokens are reported in different places: OpenAI and OpenRouter use
     * {@code prompt_tokens_details.cached_tokens}, DeepSeek {@code prompt_cache_hit_tokens}, Moonshot a
     * top-level {@code cached_tokens}. They are part of {@code prompt_tokens}, so they are taken out of the
     * input count.
     */
    private Usage parseUsage(JsonNode usage) {
        long prompt = usage.path("prompt_tokens").asLong(0);
        JsonNode details = usage.path("prompt_tokens_details");
        long cacheRead = firstCount(
                details.path("cached_tokens"), usage.path("prompt_cache_hit_tokens"), usage.path("cached_tokens"));
        long cacheWrite = details.path("cache_write_tokens").asLong(0);
        long input = Math.max(0, prompt - cacheRead - cacheWrite);
        return Usage.of(input, usage.path("completion_tokens").asLong(0), cacheRead, cacheWrite, model.cost());
    }

    private static long firstCount(JsonNode... candidates) {
        for (JsonNode candidate : candidates) {
            if (candidate.isNumber()) {
                return candidate.asLong();
            }
        }
        return 0;
    }
}
