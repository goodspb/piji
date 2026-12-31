package com.goodspb.piji.ai.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.internal.SseReader.SseEvent;
import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.completions.CompletionUsage;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Turns the chunks of an OpenAI-compatible Chat Completions stream into {@link AssistantStream} calls,
 * following pi's {@code openai-completions.ts}. One instance handles one response.
 *
 * <p>A response has at most one thinking block and one text block, each opened by its first delta and kept
 * open until the end, plus one block per tool call. Reasoning is read from whichever of
 * {@link OpenAiRequest#REASONING_FIELDS} carries it, and the field name is kept as the block's signature so
 * the reasoning goes back in the same field.
 */
public final class OpenAiEvents {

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
    public boolean accept(SseEvent sse) {
        String data = sse.data().strip();
        if (data.equals(DONE)) {
            return false;
        }
        if (data.isEmpty()) {
            return true;
        }
        ChatCompletionChunk chunk;
        try {
            JsonNode node = ObjectMappers.jsonMapper().readTree(data);
            JsonNode error = node.path("error");
            if (error.isObject()) {
                // OpenRouter and some proxies report failures inside the stream.
                String message = error.path("message").asText("");
                throw new ProviderException("Stream error: " + (message.isBlank() ? error.toString() : message));
            }
            chunk = ObjectMappers.jsonMapper().treeToValue(node, ChatCompletionChunk.class);
        } catch (JsonProcessingException e) {
            throw new ProviderException("Could not parse chunk: " + e.getOriginalMessage() + "; data=" + data);
        }
        out.start();
        Optional<ChatCompletionChunk.Choice> first =
                chunk._choices().asKnown().flatMap(choices -> choices.stream().findFirst());
        chunk._usage().asKnown()
                // Moonshot puts usage on the choice.
                .or(() -> first.flatMap(OpenAiEvents::choiceUsage))
                .ifPresent(usage -> out.usage(parseUsage(usage)));
        first.ifPresent(choice -> {
            choice._finishReason().asKnown().map(reason -> reason.asString())
                    .filter(reason -> !reason.isEmpty())
                    .ifPresent(this::mapFinishReason);
            choice._delta().asKnown().ifPresent(this::delta);
        });
        return true;
    }

    private void delta(ChatCompletionChunk.Choice.Delta delta) {
        // Reasoning first: some proxies send reasoning and answer in one delta, and thinking comes first.
        reasoning(delta);
        String content = delta._content().asKnown().orElse("");
        if (!content.isEmpty()) {
            out.textDelta(textIndex(), content);
        }
        delta._toolCalls().asKnown().orElse(List.of()).forEach(this::toolCall);
    }

    private static Optional<CompletionUsage> choiceUsage(ChatCompletionChunk.Choice choice) {
        JsonValue usage = choice._allProperties().get("usage");
        return usage == null || usage.asObject().isEmpty()
                ? Optional.empty()
                : Optional.ofNullable(usage.convert(CompletionUsage.class));
    }

    /**
     * Ends the stream after the last event: done, or an error if no finish reason came or the model stopped
     * with an error.
     *
     * @throws ProviderException if the stream ended without a finish reason
     */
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

    private void reasoning(ChatCompletionChunk.Choice.Delta delta) {
        Map<String, JsonValue> fields = delta._allProperties();
        for (String field : OpenAiRequest.REASONING_FIELDS) {
            String text = textOf(fields.get(field));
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

    private void toolCall(ChatCompletionChunk.Choice.Delta.ToolCall call) {
        int streamIndex = call._index().asKnown().map(Long::intValue).orElse(toolCalls.size());
        var function = call._function().asKnown();
        Integer index = toolCalls.get(streamIndex);
        if (index == null) {
            index = out.toolCallStart(
                    call._id().asKnown().orElse(""), function.flatMap(f -> f._name().asKnown()).orElse(""));
            toolCalls.put(streamIndex, index);
        }
        String arguments = function.flatMap(f -> f._arguments().asKnown()).orElse("");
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
    private Usage parseUsage(CompletionUsage usage) {
        long prompt = usage._promptTokens().asKnown().orElse(0L);
        var details = usage._promptTokensDetails().asKnown();
        long cacheRead = details.flatMap(d -> d._cachedTokens().asKnown())
                .or(() -> countOf(usage._allProperties().get("prompt_cache_hit_tokens")))
                .or(() -> countOf(usage._allProperties().get("cached_tokens")))
                .orElse(0L);
        long cacheWrite = details.flatMap(d -> d._cacheWriteTokens().asKnown()).orElse(0L);
        long input = Math.max(0, prompt - cacheRead - cacheWrite);
        return Usage.of(input, usage._completionTokens().asKnown().orElse(0L), cacheRead, cacheWrite, model.cost());
    }

    private static Optional<Long> countOf(@Nullable JsonValue value) {
        return value != null && value.asNumber().isPresent() && value.asNumber().get() instanceof Number number
                ? Optional.of(number.longValue())
                : Optional.empty();
    }

    private static String textOf(@Nullable JsonValue value) {
        return value != null && value.asString().isPresent() && value.asString().get() instanceof String text
                ? text
                : "";
    }
}
