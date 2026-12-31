package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.google.genai.types.BlockedReason;
import com.google.genai.types.Candidate;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponsePromptFeedback;
import com.google.genai.types.Part;
import com.google.genai.types.SafetyRating;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Turns the chunks of a Gemini {@code streamGenerateContent} stream into {@link AssistantStream} calls,
 * following pi's {@code google-generative-ai.ts}. One instance handles one response.
 *
 * <p>Every chunk is a {@code GenerateContentResponse} whose first candidate carries the next parts. Text
 * parts marked {@code thought} feed a thinking block and the others a text block; a new block starts when
 * the kind changes. A function call arrives complete and becomes a whole tool call. Thought signatures can
 * sit on any part; within a block the last non-empty one is kept, since later chunks may omit it.
 */
public final class GoogleEvents {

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
     * Handles one chunk.
     *
     * @param chunk the chunk
     */
    public void accept(GenerateContentResponse chunk) {
        out.start();
        chunks++;
        if (promptBlockError == null) {
            promptBlockError = chunk.promptFeedback()
                    .filter(feedback -> feedback.blockReason().isPresent())
                    .map(GoogleEvents::promptBlocked)
                    .orElse(null);
        }
        chunk.candidates().flatMap(candidates -> candidates.stream().findFirst()).ifPresent(this::candidate);
        chunk.usageMetadata().ifPresent(usage -> {
            long cached = usage.cachedContentTokenCount().orElse(0);
            long input = usage.promptTokenCount().orElse(0) - cached;
            long output = (long) usage.candidatesTokenCount().orElse(0) + usage.thoughtsTokenCount().orElse(0);
            out.usage(Usage.of(input, output, cached, 0, model.cost()));
        });
    }

    private void candidate(Candidate candidate) {
        for (Part part : candidate.content().flatMap(Content::parts).orElse(List.of())) {
            String signature = signature(part);
            part.text().ifPresent(text -> textPart(text, part.thought().orElse(false), signature));
            part.functionCall().ifPresent(call -> functionCall(call, signature));
        }
        candidate.finishReason().ifPresent(reason -> {
            rawStopReason = reason.toString();
            stopReason = stopReason(rawStopReason);
        });
    }

    /**
     * Ends the stream: done, or an error if the model stopped for a reason other than finishing or running
     * out of tokens.
     *
     * @throws ProviderException if the stream ended without a finish reason
     */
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
    private void functionCall(FunctionCall call, @Nullable String signature) {
        closeBlock();
        String name = call.name().orElse("");
        String provided = call.id().orElse("");
        String id = provided.isEmpty() || toolCallIds.contains(provided)
                ? name + "_" + System.currentTimeMillis() + "_" + CALL_COUNTER.incrementAndGet()
                : provided;
        toolCallIds.add(id);
        int index = out.toolCallStart(id, name);
        out.toolCallDelta(index, call.args().map(SdkJson::write).orElse("{}"));
        if (signature != null) {
            out.toolCallSignature(index, signature);
        }
        out.toolCallEnd(index);
        hasToolCalls = true;
    }

    private static @Nullable String signature(Part part) {
        return part.thoughtSignature()
                .filter(signature -> signature.length > 0)
                .map(Base64.getEncoder()::encodeToString)
                .orElse(null);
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

    private static String promptBlocked(GenerateContentResponsePromptFeedback feedback) {
        List<String> details = new ArrayList<>();
        details.add("Google prompt blocked: "
                + feedback.blockReason().map(BlockedReason::toString).orElse("unknown reason"));
        feedback.blockReasonMessage().filter(message -> !message.isEmpty()).ifPresent(details::add);
        List<String> ratings = new ArrayList<>();
        for (SafetyRating rating : feedback.safetyRatings().orElse(List.of())) {
            rating.category().ifPresent(category -> ratings.add(
                    category + rating.probability().map(probability -> " (" + probability + ")").orElse("")));
        }
        if (!ratings.isEmpty()) {
            details.add("Safety rating" + (ratings.size() == 1 ? "" : "s") + ": " + String.join(", ", ratings));
        }
        return String.join(". ", details);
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
