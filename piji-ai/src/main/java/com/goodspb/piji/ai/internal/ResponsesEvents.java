package com.goodspb.piji.ai.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.openai.core.JsonField;
import com.openai.core.JsonValue;
import com.openai.core.ObjectMappers;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseReasoningItem;
import com.openai.models.responses.ResponseStreamEvent;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Turns the events of an OpenAI Responses stream into {@link AssistantStream} calls, following pi's
 * {@code processResponsesStream}. One instance handles one response.
 *
 * <p>Each output item (reasoning, message or function call) becomes one block, tracked by its
 * {@code output_index}. When an item is done, its complete reasoning item is kept as the thinking signature
 * and its message id and phase as the text signature, so both can be replayed. Pi replaces a block with the
 * item's final text at that point; blocks here only grow, so the final text is used to complete what was
 * streamed when it continues it.
 */
public final class ResponsesEvents {

    /** Separates the parts of a reasoning summary. */
    static final String SUMMARY_SEPARATOR = "\n\n";

    private final AssistantStream out;
    private final Model model;

    /** Open blocks by output index. */
    private final Map<Integer, Slot> slots = new HashMap<>();

    /** Tool calls whose {@code output_item.done} has not arrived, by block index. */
    private final Set<Integer> unfinishedToolCalls = new LinkedHashSet<>();

    /** Names and ids of the tool calls, by block index, for error messages. */
    private final Map<Integer, String> toolCallNames = new HashMap<>();

    private @Nullable StopReason stopReason;
    private @Nullable String errorMessage;
    private boolean terminal;
    private boolean hasToolCalls;

    /**
     * Creates a handler.
     *
     * @param out the stream to feed
     * @param model the requested model, for its prices
     */
    public ResponsesEvents(AssistantStream out, Model model) {
        this.out = out;
        this.model = model;
    }

    /**
     * Handles one event. Fields are read leniently, since compatible endpoints leave some out.
     *
     * @param event the event; types that carry nothing new (created, in_progress, annotations, ...) are skipped
     * @throws ProviderException if the event reports an error
     */
    public void accept(ResponseStreamEvent event) {
        out.start();
        event.outputItemAdded().ifPresent(
                e -> e._item().asKnown().ifPresent(item -> slot(indexOf(e._outputIndex()), item)));
        event.reasoningSummaryTextDelta().ifPresent(
                e -> summaryDelta(indexOf(e._outputIndex()), textOf(e._delta())));
        event.reasoningSummaryPartDone().ifPresent(e -> {
            if (slots.get(indexOf(e._outputIndex())) instanceof Slot slot && slot.kind == Kind.THINKING) {
                slot.separatorPending = true;
            }
        });
        event.reasoningTextDelta().ifPresent(
                e -> delta(indexOf(e._outputIndex()), Kind.THINKING, textOf(e._delta())));
        event.outputTextDelta().ifPresent(e -> delta(indexOf(e._outputIndex()), Kind.TEXT, textOf(e._delta())));
        event.refusalDelta().ifPresent(e -> delta(indexOf(e._outputIndex()), Kind.TEXT, textOf(e._delta())));
        event.functionCallArgumentsDelta().ifPresent(
                e -> delta(indexOf(e._outputIndex()), Kind.TOOL_CALL, textOf(e._delta())));
        event.functionCallArgumentsDone().ifPresent(
                e -> complete(indexOf(e._outputIndex()), Kind.TOOL_CALL, textOf(e._arguments())));
        event.outputItemDone().ifPresent(
                e -> e._item().asKnown().ifPresent(item -> itemDone(indexOf(e._outputIndex()), item)));
        event.completed().ifPresent(e -> finalizeResponse(e._response().asKnown()));
        event.incomplete().ifPresent(e -> finalizeResponse(e._response().asKnown()));
        event.error().ifPresent(e -> {
            throw new ProviderException("Error Code " + e._code().asKnown().orElse("unknown") + ": "
                    + e._message().asKnown().orElse("Unknown error"));
        });
        event.failed().ifPresent(e -> {
            throw new ProviderException(failure(e._response().asKnown()));
        });
    }

    /**
     * Ends the stream: done, or an error if no terminal event came, the response did not complete, or a tool
     * call was left unfinished.
     *
     * @throws ProviderException if the stream ended early or with an unfinished tool call
     */
    public void finish() {
        if (!terminal) {
            throw new ProviderException("OpenAI Responses stream ended before a terminal response event");
        }
        StopReason reason = stopReason;
        if (reason == StopReason.TOOL_USE && !unfinishedToolCalls.isEmpty()) {
            throw new ProviderException("OpenAI Responses stream completed with an unfinished tool call: "
                    + toolCallNames.get(unfinishedToolCalls.iterator().next()));
        }
        if (reason == null || reason == StopReason.ERROR) {
            String message = errorMessage;
            out.error(StopReason.ERROR, message == null ? "OpenAI Responses request failed" : message);
        } else {
            out.done(reason);
        }
    }

    // ---- items ---------------------------------------------------------------------------------------

    private @Nullable Slot slot(int outputIndex, ResponseOutputItem item) {
        Slot existing = slots.get(outputIndex);
        if (existing != null) {
            return existing;
        }
        Slot slot;
        if (item.isReasoning()) {
            slot = new Slot(Kind.THINKING, out.thinkingStart());
        } else if (item.isMessage()) {
            slot = new Slot(Kind.TEXT, out.textStart());
        } else if (item.isFunctionCall()) {
            ResponseFunctionToolCall call = item.asFunctionCall();
            String id = textOf(call._callId()) + "|" + textOf(call._id());
            String name = textOf(call._name());
            int index = out.toolCallStart(id, name);
            unfinishedToolCalls.add(index);
            toolCallNames.put(index, name + " (" + id + ")");
            hasToolCalls = true;
            slot = new Slot(Kind.TOOL_CALL, index);
            send(slot, textOf(call._arguments()));
        } else {
            return null;
        }
        slots.put(outputIndex, slot);
        return slot;
    }

    private void summaryDelta(int outputIndex, String delta) {
        if (slots.get(outputIndex) instanceof Slot slot && slot.kind == Kind.THINKING) {
            if (slot.separatorPending && !slot.text.isEmpty()) {
                send(slot, SUMMARY_SEPARATOR);
            }
            slot.separatorPending = false;
            send(slot, delta);
        }
    }

    private void delta(int outputIndex, Kind kind, String delta) {
        if (slots.get(outputIndex) instanceof Slot slot && slot.kind == kind) {
            send(slot, delta);
        }
    }

    /** Completes a block with its final text, when that text continues what was streamed. */
    private void complete(int outputIndex, Kind kind, String text) {
        if (slots.get(outputIndex) instanceof Slot slot && slot.kind == kind) {
            complete(slot, text);
        }
    }

    private void complete(Slot slot, String text) {
        String streamed = slot.text.toString();
        if (text.length() > streamed.length() && text.startsWith(streamed)) {
            send(slot, text.substring(streamed.length()));
        }
    }

    private void send(Slot slot, String delta) {
        if (delta.isEmpty()) {
            return;
        }
        slot.text.append(delta);
        switch (slot.kind) {
            case THINKING -> out.thinkingDelta(slot.index, delta);
            case TEXT -> out.textDelta(slot.index, delta);
            case TOOL_CALL -> out.toolCallDelta(slot.index, delta);
        }
    }

    private void itemDone(int outputIndex, ResponseOutputItem item) {
        Slot slot = slot(outputIndex, item);
        if (slot == null) {
            return;
        }
        switch (slot.kind) {
            case THINKING -> {
                item.reasoning().ifPresent(reasoning -> complete(slot, reasoningText(reasoning)));
                item._json().ifPresent(json -> out.thinkingSignature(slot.index, write(json)));
                out.thinkingEnd(slot.index);
            }
            case TEXT -> {
                item.message().ifPresent(message -> {
                    var text = new StringBuilder();
                    for (var part : message._content().asKnown().orElse(List.of())) {
                        part.outputText().ifPresent(output -> text.append(textOf(output._text())));
                        part.refusal().ifPresent(refusal -> text.append(textOf(refusal._refusal())));
                    }
                    complete(slot, text.toString());
                    String phase = message._phase().asKnown().map(value -> value.asString()).orElse(null);
                    out.textSignature(slot.index, new TextSignature(textOf(message._id()), phase).encode());
                });
                out.textEnd(slot.index);
            }
            case TOOL_CALL -> {
                item.functionCall().ifPresent(call -> complete(slot, textOf(call._arguments())));
                unfinishedToolCalls.remove(slot.index);
                out.toolCallEnd(slot.index);
            }
        }
        slots.remove(outputIndex);
    }

    /** The summary, else the reasoning itself, which open models return. */
    private static String reasoningText(ResponseReasoningItem item) {
        String summary = item._summary().asKnown().orElse(List.of()).stream()
                .map(part -> textOf(part._text()))
                .collect(Collectors.joining(SUMMARY_SEPARATOR));
        return summary.isEmpty()
                ? item._content().asKnown().orElse(List.of()).stream()
                        .map(part -> textOf(part._text()))
                        .collect(Collectors.joining(SUMMARY_SEPARATOR))
                : summary;
    }

    private static int indexOf(JsonField<Long> outputIndex) {
        return outputIndex.asKnown().map(Long::intValue).orElse(-1);
    }

    private static String textOf(JsonField<String> field) {
        return field.asKnown().orElse("");
    }

    private static String write(JsonValue value) {
        try {
            return ObjectMappers.jsonMapper().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new ProviderException("Could not keep a reasoning item: " + e.getOriginalMessage());
        }
    }

    // ---- response ------------------------------------------------------------------------------------

    /**
     * Reads usage and maps the status to a stop reason. An incomplete response keeps its reason, so running
     * out of output tokens and content filtering stay apart.
     */
    private void finalizeResponse(Optional<Response> response) {
        terminal = true;
        response.flatMap(r -> r._usage().asKnown()).ifPresent(usage -> {
            var details = usage._inputTokensDetails().asKnown();
            long cacheRead = details.flatMap(d -> d._cachedTokens().asKnown()).orElse(0L);
            long cacheWrite = details.flatMap(d -> d._cacheWriteTokens().asKnown()).orElse(0L);
            // input_tokens includes cached and cache-write tokens.
            long input = Math.max(0, usage._inputTokens().asKnown().orElse(0L) - cacheRead - cacheWrite);
            out.usage(Usage.of(
                    input, usage._outputTokens().asKnown().orElse(0L), cacheRead, cacheWrite, model.cost()));
        });
        String status = response.flatMap(r -> r._status().asKnown()).map(value -> value.asString()).orElse("");
        String reason = incompleteReason(response);
        errorMessage = null;
        stopReason = switch (status) {
            case "incomplete" -> {
                if (reason.equals("max_output_tokens")) {
                    yield StopReason.LENGTH;
                }
                errorMessage = reason.isEmpty()
                        ? "Response incomplete without a provider reason"
                        : "Response incomplete: " + reason;
                yield StopReason.ERROR;
            }
            case "failed", "cancelled" -> StopReason.ERROR;
            default -> StopReason.STOP;
        };
        if (stopReason == StopReason.STOP && hasToolCalls) {
            stopReason = StopReason.TOOL_USE;
        }
    }

    private static String incompleteReason(Optional<Response> response) {
        return response.flatMap(r -> r._incompleteDetails().asKnown())
                .flatMap(details -> details._reason().asKnown())
                .map(value -> value.asString())
                .orElse("");
    }

    private static String failure(Optional<Response> response) {
        return response.flatMap(r -> r._error().asKnown())
                .map(error -> error._code().asKnown().map(code -> code.asString()).orElse("unknown") + ": "
                        + error._message().asKnown().orElse("no message"))
                .orElseGet(() -> {
                    String reason = incompleteReason(response);
                    return reason.isEmpty() ? "Unknown error (no error details in response)" : "incomplete: " + reason;
                });
    }

    private enum Kind { THINKING, TEXT, TOOL_CALL }

    /** An open block and the text streamed into it. */
    private static final class Slot {
        private final Kind kind;
        private final int index;
        private final StringBuilder text = new StringBuilder();
        private boolean separatorPending;

        private Slot(Kind kind, int index) {
            this.kind = kind;
            this.index = index;
        }
    }
}
