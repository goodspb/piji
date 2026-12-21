package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.internal.SseReader.SseEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Turns the chunks of a Gemini {@code streamGenerateContent} stream into {@link AssistantStream} calls,
 * following pi's {@code google-generative-ai.ts}. One instance handles one response.
 *
 * <p>Every chunk is a {@code GenerateContentResponse} whose first candidate carries the next parts. Text
 * parts marked {@code thought} feed a thinking block and the others a text block; a new block starts when
 * the kind changes. A function call arrives complete and becomes a whole tool call. Thought signatures can
 * sit on any part; within a block the last non-empty one is kept, since later chunks may omit it.
 */
public final class GoogleEvents implements SseRunner.Handler {

    /** Makes generated tool call ids unique within the process. */
    private static final AtomicLong CALL_COUNTER = new AtomicLong();

    private final AssistantStream out;
    private final Model model;

    private final Set<String> toolCallIds = new HashSet<>();
    private @Nullable Block block;
    private @Nullable StopReason stopReason;
    private @Nullable String rawStopReason;
    private @Nullable String promptBlockError;
    private boolean hasToolCalls;
    private int chunks;

    /**
     * Creates a handler.
     *
     * @param out the stream to feed
     * @param model the requested model, for its prices
     */
    public GoogleEvents(AssistantStream out, Model model) {
        this.out = out;
        this.model = model;
    }

    /**
     * Handles one server-sent event.
     *
     * @param sse the event
     * @return {@code true}: the stream ends when the server closes it
     * @throws ProviderException if the chunk reports an error or cannot be read
     */
    @Override
    public boolean accept(SseEvent sse) {
        String data = sse.data().strip();
        if (data.isEmpty()) {
            return true;
        }
        JsonNode chunk;
        try {
            chunk = Json.MAPPER.readTree(data);
        } catch (JacksonException e) {
            throw new ProviderException("Could not parse chunk: " + e.getOriginalMessage() + "; data=" + data);
        }
        if (chunk.get("error") instanceof JsonNode error && error.isObject()) {
            throw new ProviderException(apiError(error));
        }
        out.start();
        chunks++;
        JsonNode feedback = chunk.path("promptFeedback");
        if (promptBlockError == null && feedback.hasNonNull("blockReason")) {
            promptBlockError = promptBlocked(feedback);
        }
        JsonNode candidate = chunk.path("candidates").path(0);
        for (JsonNode part : candidate.path("content").path("parts")) {
            if (part.get("text") instanceof JsonNode text && text.isString()) {
                textPart(text.asString(), part.path("thought").asBoolean(false), signature(part));
            }
            if (part.get("functionCall") instanceof JsonNode call && call.isObject()) {
                functionCall(call, signature(part));
            }
        }
        if (candidate.get("finishReason") instanceof JsonNode reason && reason.isString()) {
            rawStopReason = reason.asString();
            stopReason = stopReason(rawStopReason);
        }
        if (chunk.get("usageMetadata") instanceof JsonNode usage && usage.isObject()) {
            long cached = usage.path("cachedContentTokenCount").asLong(0);
            long input = usage.path("promptTokenCount").asLong(0) - cached;
            long output = usage.path("candidatesTokenCount").asLong(0) + usage.path("thoughtsTokenCount").asLong(0);
            out.usage(Usage.of(input, output, cached, 0, model.cost()));
        }
        return true;
    }

    /**
     * Ends the stream: done, or an error if the model stopped for a reason other than finishing or running
     * out of tokens.
     *
     * @throws ProviderException if the stream ended without a finish reason
     */
    @Override
    public void finish() {
        closeBlock();
        StopReason reason = stopReason;
        if (reason == null) {
            String blocked = promptBlockError;
            throw new ProviderException(blocked != null ? blocked
                    : "Google stream ended without a finish reason after receiving " + chunks
                            + (chunks == 1 ? " chunk" : " chunks"));
        }
        if (reason == StopReason.ERROR) {
            out.error(StopReason.ERROR, "Provider stopped with: " + rawStopReason);
        } else {
            out.done(reason == StopReason.STOP && hasToolCalls ? StopReason.TOOL_USE : reason);
        }
    }

    // ---- parts ---------------------------------------------------------------------------------------

    private void textPart(String text, boolean thought, @Nullable String signature) {
        Block current = block;
        if (current == null || current.thought != thought) {
            closeBlock();
            current = new Block(thought ? out.thinkingStart() : out.textStart(), thought);
            block = current;
        }
        if (!text.isEmpty()) {
            if (thought) {
                out.thinkingDelta(current.index, text);
            } else {
                out.textDelta(current.index, text);
            }
        }
        if (signature != null) {
            current.signature = signature;
        }
    }

    private void closeBlock() {
        Block current = block;
        if (current == null) {
            return;
        }
        block = null;
        String signature = current.signature;
        if (current.thought) {
            if (signature != null) {
                out.thinkingSignature(current.index, signature);
            }
            out.thinkingEnd(current.index);
        } else {
            if (signature != null) {
                out.textSignature(current.index, signature);
            }
            out.textEnd(current.index);
        }
    }

    /** A function call ends the open block and arrives as one complete tool call. */
    private void functionCall(JsonNode call, @Nullable String signature) {
        closeBlock();
        String name = call.path("name").asString("");
        String provided = call.path("id").asString("");
        String id = provided.isEmpty() || toolCallIds.contains(provided)
                ? name + "_" + System.currentTimeMillis() + "_" + CALL_COUNTER.incrementAndGet()
                : provided;
        toolCallIds.add(id);
        JsonNode args = call.get("args");
        int index = out.toolCallStart(id, name);
        out.toolCallDelta(index, args != null && args.isObject() ? Json.MAPPER.writeValueAsString(args) : "{}");
        if (signature != null) {
            out.toolCallSignature(index, signature);
        }
        out.toolCallEnd(index);
        hasToolCalls = true;
    }

    private static @Nullable String signature(JsonNode part) {
        String signature = part.path("thoughtSignature").asString("");
        return signature.isEmpty() ? null : signature;
    }

    // ---- outcome -------------------------------------------------------------------------------------

    /** Maps a finish reason: tokens running out is a length stop, any reason but a normal stop an error. */
    static StopReason stopReason(String finishReason) {
        return switch (finishReason) {
            case "STOP" -> StopReason.STOP;
            case "MAX_TOKENS", "CONTINUATION" -> StopReason.LENGTH;
            default -> StopReason.ERROR;
        };
    }

    private static String promptBlocked(JsonNode feedback) {
        List<String> details = new ArrayList<>();
        details.add("Google prompt blocked: " + feedback.path("blockReason").asString("unknown reason"));
        String message = feedback.path("blockReasonMessage").asString("");
        if (!message.isEmpty()) {
            details.add(message);
        }
        List<String> ratings = new ArrayList<>();
        for (JsonNode rating : feedback.path("safetyRatings")) {
            String category = rating.path("category").asString("");
            if (!category.isEmpty()) {
                String probability = rating.path("probability").asString("");
                ratings.add(probability.isEmpty() ? category : category + " (" + probability + ")");
            }
        }
        if (!ratings.isEmpty()) {
            details.add("Safety rating" + (ratings.size() == 1 ? "" : "s") + ": " + String.join(", ", ratings));
        }
        return String.join(". ", details);
    }

    private static String apiError(JsonNode error) {
        String status = error.path("status").asString("");
        return "Google API error " + error.path("code").asString("unknown") + (status.isEmpty() ? "" : " " + status)
                + ": " + error.path("message").asString("Unknown error");
    }

    /** The open text or thinking block. */
    private static final class Block {
        private final int index;
        private final boolean thought;
        private @Nullable String signature;

        private Block(int index, boolean thought) {
            this.index = index;
            this.thought = thought;
        }
    }
}
