package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.internal.SseReader.SseEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Turns the server-sent events of an Anthropic Messages stream into {@link AssistantStream} calls,
 * following pi's {@code anthropic-messages.ts}. One instance handles one response.
 */
public final class AnthropicEvents implements SseRunner.Handler {

    /** The SSE event names that carry message events; others, such as {@code ping}, are skipped. */
    private static final Set<String> MESSAGE_EVENTS = Set.of(
            "message_start", "message_delta", "message_stop",
            "content_block_start", "content_block_delta", "content_block_stop");

    private final AssistantStream out;
    private final Model model;

    /** Open blocks by Anthropic's block index. */
    private final Map<Integer, Block> open = new HashMap<>();

    private long input;
    private long output;
    private long cacheRead;
    private long cacheWrite;
    private @Nullable StopReason stopReason;
    private @Nullable String errorMessage;
    private boolean sawStart;
    private boolean sawStop;

    /**
     * Creates a handler.
     *
     * @param out the stream to feed
     * @param model the requested model, for its prices
     */
    public AnthropicEvents(AssistantStream out, Model model) {
        this.out = out;
        this.model = model;
    }

    /**
     * Handles one server-sent event.
     *
     * @param sse the event
     * @return always {@code true}: the stream ends when the server closes it
     * @throws ProviderException if the event reports an error or cannot be read
     */
    @Override
    public boolean accept(SseEvent sse) {
        String name = sse.event();
        if ("error".equals(name)) {
            throw new ProviderException(streamError(sse.data()));
        }
        if (name == null || !MESSAGE_EVENTS.contains(name)) {
            return true;
        }
        JsonNode event;
        try {
            event = Json.MAPPER.readTree(sse.data());
        } catch (JacksonException e) {
            throw new ProviderException(
                    "Could not parse Anthropic SSE event " + name + ": " + e.getOriginalMessage() + "; data=" + sse.data());
        }
        switch (event.path("type").asString("")) {
            case "message_start" -> messageStart(event.path("message"));
            case "content_block_start" -> blockStart(event.path("index").asInt(), event.path("content_block"));
            case "content_block_delta" -> blockDelta(event.path("index").asInt(), event.path("delta"));
            case "content_block_stop" -> blockStop(event.path("index").asInt());
            case "message_delta" -> messageDelta(event);
            case "message_stop" -> sawStop = true;
            default -> {
                // A type this client does not know yet.
            }
        }
        return true;
    }

    /**
     * Ends the stream after the last event: done, or an error if the response was incomplete or the model
     * stopped with an error.
     *
     * @throws ProviderException if the response ended early or without a stop reason
     */
    @Override
    public void finish() {
        if (sawStart && !sawStop) {
            throw new ProviderException("Anthropic stream ended before message_stop");
        }
        StopReason reason = stopReason;
        if (reason == null) {
            throw new ProviderException("Anthropic stream ended without a stop reason");
        }
        if (reason == StopReason.ERROR) {
            String message = errorMessage;
            out.error(StopReason.ERROR, message == null ? "An unknown error occurred" : message);
        } else {
            out.done(reason);
        }
    }

    private void messageStart(JsonNode message) {
        sawStart = true;
        JsonNode usage = message.path("usage");
        input = usage.path("input_tokens").asLong(0);
        output = usage.path("output_tokens").asLong(0);
        cacheRead = usage.path("cache_read_input_tokens").asLong(0);
        cacheWrite = usage.path("cache_creation_input_tokens").asLong(0);
        out.start();
        publishUsage();
    }

    private void blockStart(int index, JsonNode block) {
        switch (block.path("type").asString("")) {
            case "text" -> {
                int at = out.textStart();
                open.put(index, new Block(Kind.TEXT, at));
                String text = block.path("text").asString("");
                if (!text.isEmpty()) {
                    out.textDelta(at, text);
                }
            }
            case "thinking" -> {
                int at = out.thinkingStart();
                open.put(index, new Block(Kind.THINKING, at));
                String thinking = block.path("thinking").asString("");
                if (!thinking.isEmpty()) {
                    out.thinkingDelta(at, thinking);
                }
                String signature = block.path("signature").asString("");
                if (!signature.isEmpty()) {
                    out.thinkingSignature(at, signature);
                }
            }
            case "redacted_thinking" -> out.redactedThinking(block.path("data").asString(""));
            case "tool_use" -> {
                int at = out.toolCallStart(block.path("id").asString(""), block.path("name").asString(""));
                open.put(index, new Block(Kind.TOOL_CALL, at));
                // The arguments usually arrive as deltas after an empty object; keep any that came up front.
                JsonNode input = block.path("input");
                if (input.isObject() && !input.isEmpty()) {
                    out.toolCallDelta(at, input.toString());
                }
            }
            default -> {
                // Server tool blocks and other types piji does not use.
            }
        }
    }

    private void blockDelta(int index, JsonNode delta) {
        Block block = open.get(index);
        if (block == null) {
            return;
        }
        switch (delta.path("type").asString("")) {
            case "text_delta" -> {
                if (block.kind() == Kind.TEXT) {
                    out.textDelta(block.index(), delta.path("text").asString(""));
                }
            }
            case "thinking_delta" -> {
                if (block.kind() == Kind.THINKING) {
                    out.thinkingDelta(block.index(), delta.path("thinking").asString(""));
                }
            }
            case "signature_delta" -> {
                if (block.kind() == Kind.THINKING) {
                    out.thinkingSignature(block.index(), delta.path("signature").asString(""));
                }
            }
            case "input_json_delta" -> {
                if (block.kind() == Kind.TOOL_CALL) {
                    out.toolCallDelta(block.index(), delta.path("partial_json").asString(""));
                }
            }
            default -> {
                // Citations and other deltas piji does not use.
            }
        }
    }

    private void blockStop(int index) {
        Block block = open.remove(index);
        if (block == null) {
            return;
        }
        switch (block.kind()) {
            case TEXT -> out.textEnd(block.index());
            case THINKING -> out.thinkingEnd(block.index());
            case TOOL_CALL -> out.toolCallEnd(block.index());
        }
    }

    private void messageDelta(JsonNode event) {
        JsonNode delta = event.path("delta");
        String reason = delta.path("stop_reason").asString("");
        if (!reason.isEmpty()) {
            mapStopReason(reason, delta.path("stop_details"));
        }
        // Only fields that are present: proxies may leave out the input count sent in message_start.
        JsonNode usage = event.path("usage");
        input = countOr(usage, "input_tokens", input);
        output = countOr(usage, "output_tokens", output);
        cacheRead = countOr(usage, "cache_read_input_tokens", cacheRead);
        cacheWrite = countOr(usage, "cache_creation_input_tokens", cacheWrite);
        publishUsage();
    }

    private void mapStopReason(String reason, JsonNode details) {
        switch (reason) {
            // pause_turn: resubmitting continues the turn; stop_sequence: piji sends none.
            case "end_turn", "pause_turn", "stop_sequence" -> stopReason = StopReason.STOP;
            case "max_tokens" -> stopReason = StopReason.LENGTH;
            case "tool_use" -> stopReason = StopReason.TOOL_USE;
            case "refusal" -> {
                stopReason = StopReason.ERROR;
                String explanation = details.path("explanation").asString("");
                errorMessage = explanation.isBlank() ? "The model refused to complete the request" : explanation;
            }
            case "sensitive" -> {
                stopReason = StopReason.ERROR;
                errorMessage = "Provider stopped with: sensitive";
            }
            default -> throw new ProviderException("Unhandled stop reason: " + reason);
        }
    }

    private void publishUsage() {
        out.usage(Usage.of(input, output, cacheRead, cacheWrite, model.cost()));
    }

    private static long countOr(JsonNode usage, String field, long fallback) {
        JsonNode value = usage.path(field);
        return value.isNumber() ? value.asLong() : fallback;
    }

    /** Formats an in-stream {@code error} event, such as an overload after the response started. */
    private static String streamError(String data) {
        try {
            JsonNode error = Json.MAPPER.readTree(data).path("error");
            String message = error.path("message").asString("");
            if (!message.isBlank()) {
                String type = error.path("type").asString("");
                return type.isBlank() ? "Anthropic stream error: " + message
                        : "Anthropic stream error (" + type + "): " + message;
            }
        } catch (JacksonException e) {
            // Not JSON: quote it below.
        }
        return "Anthropic stream error: " + data;
    }

    private enum Kind { TEXT, THINKING, TOOL_CALL }

    private record Block(Kind kind, int index) {}
}
