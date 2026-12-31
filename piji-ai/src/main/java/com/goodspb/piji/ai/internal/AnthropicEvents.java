package com.goodspb.piji.ai.internal;

import com.anthropic.core.JsonField;
import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.RawContentBlockDeltaEvent;
import com.anthropic.models.messages.RawContentBlockStartEvent;
import com.anthropic.models.messages.RawMessageDeltaEvent;
import com.anthropic.models.messages.RawMessageStartEvent;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Turns the SDK's events of an Anthropic Messages stream into {@link AssistantStream} calls,
 * following pi's {@code anthropic-messages.ts}. One instance handles one response.
 */
public final class AnthropicEvents {

    private final AssistantStream out;
    private final Model model;

    /** Open blocks by Anthropic's block index. */
    private final Map<Long, Block> open = new HashMap<>();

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
     * Handles one event. Fields are read leniently, since compatible endpoints leave some out.
     *
     * @param event the event; types this client does not know are skipped
     * @throws ProviderException if the model stopped for a reason piji does not know
     */
    public void accept(RawMessageStreamEvent event) {
        event.messageStart().ifPresent(this::messageStart);
        event.contentBlockStart().ifPresent(this::blockStart);
        event.contentBlockDelta().ifPresent(this::blockDelta);
        event.contentBlockStop().ifPresent(stop -> blockStop(stop._index().asKnown().orElse(0L)));
        event.messageDelta().ifPresent(this::messageDelta);
        event.messageStop().ifPresent(stop -> sawStop = true);
    }

    /**
     * Ends the stream after the last event: done, or an error if the response was incomplete or the model
     * stopped with an error.
     *
     * @throws ProviderException if the response ended early or without a stop reason
     */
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

    private void messageStart(RawMessageStartEvent event) {
        sawStart = true;
        event._message().asKnown().flatMap(message -> message._usage().asKnown()).ifPresent(usage -> {
            input = countOr(usage._inputTokens(), 0);
            output = countOr(usage._outputTokens(), 0);
            cacheRead = countOr(usage._cacheReadInputTokens(), 0);
            cacheWrite = countOr(usage._cacheCreationInputTokens(), 0);
        });
        out.start();
        publishUsage();
    }

    private void blockStart(RawContentBlockStartEvent event) {
        long index = event._index().asKnown().orElse(0L);
        // Server tool blocks and other types piji does not use match none of these.
        event._contentBlock().asKnown().ifPresent(content -> {
            content.text().ifPresent(block -> {
                int at = out.textStart();
                open.put(index, new Block(Kind.TEXT, at));
                String text = textOf(block._text());
                if (!text.isEmpty()) {
                    out.textDelta(at, text);
                }
            });
            content.thinking().ifPresent(block -> {
                int at = out.thinkingStart();
                open.put(index, new Block(Kind.THINKING, at));
                String thinking = textOf(block._thinking());
                if (!thinking.isEmpty()) {
                    out.thinkingDelta(at, thinking);
                }
                String signature = textOf(block._signature());
                if (!signature.isEmpty()) {
                    out.thinkingSignature(at, signature);
                }
            });
            content.redactedThinking().ifPresent(block -> out.redactedThinking(textOf(block._data())));
            content.toolUse().ifPresent(block -> {
                int at = out.toolCallStart(textOf(block._id()), textOf(block._name()));
                open.put(index, new Block(Kind.TOOL_CALL, at));
                // The arguments usually arrive as deltas after an empty object; keep any that came up front.
                String arguments = json(block._input());
                if (arguments.startsWith("{") && !arguments.equals("{}")) {
                    out.toolCallDelta(at, arguments);
                }
            });
        });
    }

    private void blockDelta(RawContentBlockDeltaEvent event) {
        Block block = open.get(event._index().asKnown().orElse(0L));
        if (block == null) {
            return;
        }
        // Citations and other deltas piji does not use match none of these.
        event._delta().asKnown().ifPresent(delta -> {
            switch (block.kind()) {
                case TEXT -> delta.text().ifPresent(text -> out.textDelta(block.index(), textOf(text._text())));
                case THINKING -> {
                    delta.thinking().ifPresent(
                            thinking -> out.thinkingDelta(block.index(), textOf(thinking._thinking())));
                    delta.signature().ifPresent(
                            signature -> out.thinkingSignature(block.index(), textOf(signature._signature())));
                }
                case TOOL_CALL -> delta.inputJson().ifPresent(
                        input -> out.toolCallDelta(block.index(), textOf(input._partialJson())));
            }
        });
    }

    private void blockStop(long index) {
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

    private void messageDelta(RawMessageDeltaEvent event) {
        event._delta().asKnown().ifPresent(delta -> delta._stopReason().asKnown().ifPresent(reason -> mapStopReason(
                reason.asString(),
                delta._stopDetails().asKnown().map(details -> textOf(details._explanation())).orElse(""))));
        // Only fields that are present: proxies may leave out the input count sent in message_start.
        event._usage().asKnown().ifPresent(usage -> {
            input = countOr(usage._inputTokens(), input);
            output = countOr(usage._outputTokens(), output);
            cacheRead = countOr(usage._cacheReadInputTokens(), cacheRead);
            cacheWrite = countOr(usage._cacheCreationInputTokens(), cacheWrite);
        });
        publishUsage();
    }

    private void mapStopReason(String reason, String explanation) {
        switch (reason) {
            // pause_turn: resubmitting continues the turn; stop_sequence: piji sends none.
            case "end_turn", "pause_turn", "stop_sequence" -> stopReason = StopReason.STOP;
            case "max_tokens" -> stopReason = StopReason.LENGTH;
            case "tool_use" -> stopReason = StopReason.TOOL_USE;
            case "refusal" -> {
                stopReason = StopReason.ERROR;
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

    private static long countOr(JsonField<Long> count, long fallback) {
        return count.asKnown().orElse(fallback);
    }

    private static String textOf(JsonField<String> field) {
        return field.asKnown().orElse("");
    }

    private static String json(JsonValue value) {
        try {
            return ObjectMappers.jsonMapper().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new ProviderException("Could not read tool call arguments: " + e.getOriginalMessage());
        }
    }

    private enum Kind { TEXT, THINKING, TOOL_CALL }

    private record Block(Kind kind, int index) {}
}
