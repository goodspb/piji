package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.internal.SseReader.SseEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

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
public final class ResponsesEvents implements SseRunner.Handler {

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
     * Handles one server-sent event.
     *
     * @param sse the event
     * @return {@code true}: the stream ends when the server closes it
     * @throws ProviderException if the event reports an error or cannot be read
     */
    @Override
    public boolean accept(SseEvent sse) {
        String data = sse.data().strip();
        if (data.isEmpty() || data.equals("[DONE]")) {
            return true;
        }
        JsonNode event;
        try {
            event = Json.MAPPER.readTree(data);
        } catch (JacksonException e) {
            throw new ProviderException("Could not parse event: " + e.getOriginalMessage() + "; data=" + data);
        }
        out.start();
        int outputIndex = event.path("output_index").asInt(-1);
        switch (event.path("type").asString("")) {
            case "response.output_item.added" -> slot(outputIndex, event.path("item"));
            case "response.reasoning_summary_text.delta" -> summaryDelta(outputIndex, event.path("delta").asString(""));
            case "response.reasoning_summary_part.done" -> {
                if (slots.get(outputIndex) instanceof Slot slot && slot.kind == Kind.THINKING) {
                    slot.separatorPending = true;
                }
            }
            case "response.reasoning_text.delta" -> delta(outputIndex, Kind.THINKING, event.path("delta").asString(""));
            case "response.output_text.delta", "response.refusal.delta" ->
                    delta(outputIndex, Kind.TEXT, event.path("delta").asString(""));
            case "response.function_call_arguments.delta" ->
                    delta(outputIndex, Kind.TOOL_CALL, event.path("delta").asString(""));
            case "response.function_call_arguments.done" ->
                    complete(outputIndex, Kind.TOOL_CALL, event.path("arguments").asString(""));
            case "response.output_item.done" -> itemDone(outputIndex, event.path("item"));
            case "response.completed", "response.incomplete" -> finalizeResponse(event.path("response"));
            case "error" -> throw new ProviderException("Error Code " + event.path("code").asString("unknown") + ": "
                    + event.path("message").asString("Unknown error"));
            case "response.failed" -> throw new ProviderException(failure(event.path("response")));
            default -> {
                // Other events (created, in_progress, content_part, annotations, ...) carry nothing new.
            }
        }
        return true;
    }

    /**
     * Ends the stream: done, or an error if no terminal event came, the response did not complete, or a tool
     * call was left unfinished.
     *
     * @throws ProviderException if the stream ended early or with an unfinished tool call
     */
    @Override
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

    private @Nullable Slot slot(int outputIndex, JsonNode item) {
        Slot existing = slots.get(outputIndex);
        if (existing != null) {
            return existing;
        }
        Slot slot = switch (item.path("type").asString("")) {
            case "reasoning" -> new Slot(Kind.THINKING, out.thinkingStart());
            case "message" -> new Slot(Kind.TEXT, out.textStart());
            case "function_call" -> {
                String id = item.path("call_id").asString("") + "|" + item.path("id").asString("");
                String name = item.path("name").asString("");
                int index = out.toolCallStart(id, name);
                unfinishedToolCalls.add(index);
                toolCallNames.put(index, name + " (" + id + ")");
                hasToolCalls = true;
                yield new Slot(Kind.TOOL_CALL, index);
            }
            default -> null;
        };
        if (slot == null) {
            return null;
        }
        slots.put(outputIndex, slot);
        if (slot.kind == Kind.TOOL_CALL) {
            String arguments = item.path("arguments").asString("");
            if (!arguments.isEmpty()) {
                send(slot, arguments);
            }
        }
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

    private void itemDone(int outputIndex, JsonNode item) {
        Slot slot = slot(outputIndex, item);
        if (slot == null) {
            return;
        }
        switch (slot.kind) {
            case THINKING -> {
                String summary = joinTexts(item.path("summary"), "text", SUMMARY_SEPARATOR);
                complete(slot, summary.isEmpty() ? joinTexts(item.path("content"), "text", SUMMARY_SEPARATOR) : summary);
                out.thinkingSignature(slot.index, Json.MAPPER.writeValueAsString(item));
                out.thinkingEnd(slot.index);
            }
            case TEXT -> {
                var text = new StringBuilder();
                for (JsonNode part : item.path("content")) {
                    text.append(part.path("type").asString("").equals("refusal")
                            ? part.path("refusal").asString("")
                            : part.path("text").asString(""));
                }
                complete(slot, text.toString());
                String phase = item.path("phase").asString("");
                out.textSignature(slot.index,
                        new TextSignature(item.path("id").asString(""), phase.isEmpty() ? null : phase).encode());
                out.textEnd(slot.index);
            }
            case TOOL_CALL -> {
                complete(slot, item.path("arguments").asString(""));
                unfinishedToolCalls.remove(slot.index);
                out.toolCallEnd(slot.index);
            }
        }
        slots.remove(outputIndex);
    }

    private static String joinTexts(JsonNode parts, String field, String separator) {
        List<String> texts = new ArrayList<>();
        for (JsonNode part : parts) {
            texts.add(part.path(field).asString(""));
        }
        return String.join(separator, texts);
    }

    // ---- response ------------------------------------------------------------------------------------

    /**
     * Reads usage and maps the status to a stop reason. An incomplete response keeps its reason, so running
     * out of output tokens and content filtering stay apart.
     */
    private void finalizeResponse(JsonNode response) {
        terminal = true;
        JsonNode usage = response.path("usage");
        if (usage.isObject()) {
            JsonNode details = usage.path("input_tokens_details");
            long cacheRead = details.path("cached_tokens").asLong(0);
            long cacheWrite = details.path("cache_write_tokens").asLong(0);
            // input_tokens includes cached and cache-write tokens.
            long input = Math.max(0, usage.path("input_tokens").asLong(0) - cacheRead - cacheWrite);
            out.usage(Usage.of(input, usage.path("output_tokens").asLong(0), cacheRead, cacheWrite, model.cost()));
        }
        String status = response.path("status").asString("");
        String reason = response.path("incomplete_details").path("reason").asString("");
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

    private static String failure(JsonNode response) {
        JsonNode error = response.path("error");
        if (error.isObject()) {
            return error.path("code").asString("unknown") + ": " + error.path("message").asString("no message");
        }
        String reason = response.path("incomplete_details").path("reason").asString("");
        return reason.isEmpty() ? "Unknown error (no error details in response)" : "incomplete: " + reason;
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
