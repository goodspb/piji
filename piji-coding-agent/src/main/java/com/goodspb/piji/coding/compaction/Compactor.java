package com.goodspb.piji.coding.compaction;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.SessionMessage;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes the summary of a {@link CompactionPreparation}, Pi's {@code compact}. The conversation is serialized to
 * text, so the model reads it instead of continuing it, and sent to the same model with a summarization prompt.
 * A split turn gets a second, shorter summary of the turn's start, appended after the history summary.
 */
public final class Compactor {

    private Compactor() {}

    /**
     * The outcome of a compaction, ready to be written as a compaction entry.
     *
     * @param summary the summary, followed by the lists of files read and modified
     * @param firstKeptEntryId the first entry the context keeps
     * @param tokensBefore the context size before compaction
     * @param usage the tokens the summarization requests used
     * @param details the files read and modified, for the next compaction
     */
    public record Result(String summary, String firstKeptEntryId, long tokensBefore, Usage usage,
            ObjectNode details) {}

    /**
     * Summarizes a prepared compaction. The output limit is the model's own; the options otherwise apply as
     * given (API key, thinking level, cancellation, retries).
     *
     * @param preparation what to summarize
     * @param ai the client to call the model with
     * @param model the model that writes the summary
     * @param options request options
     * @param customInstructions what the summary should focus on, if anything
     * @return the summary
     * @throws CompactionException if a request fails, is cancelled, hits the output limit or calls a tool
     */
    public static Result compact(CompactionPreparation preparation, PijiAi ai, Model model, StreamOptions options,
            @Nullable String customInstructions) {
        StreamOptions request = options.withMaxTokens(null);
        String instructions = customInstructions == null || customInstructions.isBlank() ? null : customInstructions;
        String summary;
        Usage usage;
        if (preparation.splitTurn() && !preparation.turnPrefixMessages().isEmpty()) {
            String history = preparation.previousSummary() == null ? "No prior history."
                    : preparation.previousSummary();
            usage = Usage.EMPTY;
            if (!preparation.messagesToSummarize().isEmpty()) {
                AssistantMessage response = summarize(ai, model, request, historyPrompt(
                        preparation.messagesToSummarize(), preparation.previousSummary(), instructions),
                        "Summarization");
                history = response.text();
                usage = response.usage();
            }
            AssistantMessage prefix = summarize(ai, model, request,
                    turnPrefixPrompt(preparation.turnPrefixMessages(), instructions), "Turn prefix summarization");
            summary = history + "\n\n---\n\n**Turn Context (split turn):**\n\n" + prefix.text();
            usage = usage.plus(prefix.usage());
        } else {
            AssistantMessage response = summarize(ai, model, request, historyPrompt(
                    preparation.messagesToSummarize(), preparation.previousSummary(), instructions), "Summarization");
            summary = response.text();
            usage = response.usage();
        }
        FileOperations files = preparation.fileOperations();
        return new Result(summary + files.format(), preparation.firstKeptEntryId(), preparation.tokensBefore(),
                usage, files.details());
    }

    /** The prompt for the history summary, or for updating the previous one. */
    static String historyPrompt(List<AgentMessage> messages, @Nullable String previousSummary,
            @Nullable String instructions) {
        String base = previousSummary == null ? CompactionPrompts.SUMMARIZE : CompactionPrompts.UPDATE;
        if (instructions != null) {
            base += "\n\nAdditional focus: " + instructions;
        }
        var prompt = new StringBuilder("<conversation>\n").append(serialize(messages)).append("\n</conversation>\n\n");
        if (previousSummary != null) {
            prompt.append("<previous-summary>\n").append(previousSummary).append("\n</previous-summary>\n\n");
        }
        return prompt.append(base).toString();
    }

    /** The prompt for the summary of a split turn's start. */
    static String turnPrefixPrompt(List<AgentMessage> messages, @Nullable String instructions) {
        String prompt = "# Conversation\n" + serialize(messages) + "\n\n# Instructions\n"
                + CompactionPrompts.TURN_PREFIX;
        return instructions == null ? prompt : prompt + "\n\nAdditional focus: " + instructions;
    }

    private static String serialize(List<AgentMessage> messages) {
        return ConversationText.serialize(SessionMessage.convertToLlm(messages));
    }

    /** Sends one summarization request and rejects responses that must not become a checkpoint. */
    private static AssistantMessage summarize(PijiAi ai, Model model, StreamOptions options, String prompt,
            String label) {
        Context context = Context.of(CompactionPrompts.SYSTEM, List.of(), List.of(UserMessage.of(prompt)));
        AssistantMessage response = ai.complete(model, context, options);
        switch (response.stopReason()) {
            case ERROR -> throw new CompactionException(label + " failed: "
                    + (response.errorMessage() == null ? "Unknown error" : response.errorMessage()));
            case ABORTED -> throw new CompactionException(label + " was cancelled");
            case LENGTH -> throw new CompactionException(
                    label + " failed: generation hit the token cap and the summary is incomplete");
            default -> { }
        }
        if (response.content().stream().anyMatch(ToolCall.class::isInstance)) {
            throw new CompactionException(label + " attempted to call a tool");
        }
        return response;
    }
}
