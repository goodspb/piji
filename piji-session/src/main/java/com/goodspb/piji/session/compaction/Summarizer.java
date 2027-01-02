package com.goodspb.piji.session.compaction;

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
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Writes the summary of a {@link CompactionPlan}. The conversation is serialized to text, so the model reads it
 * instead of continuing it, and sent with a summarization prompt. A split turn gets a second, shorter summary of
 * the turn's start, appended after the history summary.
 *
 * @param ai the client to call the model with
 * @param model the model that writes the summary
 * @param options request options such as the API key, thinking level and cancellation; the output limit is always
 *     the model's own
 * @param prompts what the model is asked
 * @param details what else to add to the summary
 */
public record Summarizer(PijiAi ai, Model model, StreamOptions options, CompactionPrompts prompts,
        CompactionDetails details) {

    /**
     * Creates a summarizer with the default prompts and no details.
     *
     * @param ai the client to call the model with
     * @param model the model that writes the summary
     * @param options request options
     */
    public Summarizer(PijiAi ai, Model model, StreamOptions options) {
        this(ai, model, options, CompactionPrompts.DEFAULT, CompactionDetails.NONE);
    }

    /**
     * Replaces the prompts.
     *
     * @param prompts what the model is asked
     * @return the changed copy
     */
    public Summarizer withPrompts(CompactionPrompts prompts) {
        return new Summarizer(ai, model, options, prompts, details);
    }

    /**
     * Replaces what is added to the summary.
     *
     * @param details collects the details
     * @return the changed copy
     */
    public Summarizer withDetails(CompactionDetails details) {
        return new Summarizer(ai, model, options, prompts, details);
    }

    /**
     * A finished summary.
     *
     * @param text the summary, followed by the text of the collected details
     * @param usage the tokens the requests used
     * @param details the data of the collected details, if any
     */
    public record Summary(String text, Usage usage, @Nullable JsonNode details) {}

    /**
     * Summarizes what a compaction removes from a session's context.
     *
     * @param preparation the prepared compaction
     * @param instructions what the summary should focus on, if anything
     * @return the summary with what its compaction entry records
     * @throws CompactionException if a request fails, is cancelled, hits the output limit or calls a tool
     */
    public CompactionResult summarize(CompactionPreparation preparation, @Nullable String instructions) {
        Summary summary = summarize(preparation.messagesToSummarize(),
                preparation.splitTurn() ? preparation.turnPrefixMessages() : List.of(),
                preparation.previousSummary(), preparation.previousDetails(), instructions);
        return new CompactionResult(summary.text(), preparation.firstKeptEntryId(), preparation.tokensBefore(),
                summary.usage(), summary.details());
    }

    /**
     * Summarizes what a plan removes from the context. A plan does not know the details of an earlier compaction;
     * an application that keeps them passes them to
     * {@link #summarize(List, List, String, JsonNode, String) the other overload}.
     *
     * @param plan the planned compaction
     * @param instructions what the summary should focus on, if anything
     * @return the summary
     * @throws CompactionException if a request fails, is cancelled, hits the output limit or calls a tool
     */
    public Summary summarize(CompactionPlan plan, @Nullable String instructions) {
        return summarize(plan.messagesToSummarize(), plan.turnPrefixMessages(), plan.previousSummary(), null,
                instructions);
    }

    /**
     * Summarizes messages.
     *
     * @param messages the messages folded into the summary
     * @param turnPrefix for a split turn, the messages of the turn before the cut; otherwise empty
     * @param previousSummary the summary to update, if any
     * @param previousDetails the details recorded with that summary, if any
     * @param instructions what the summary should focus on, if anything
     * @return the summary
     * @throws CompactionException if a request fails, is cancelled, hits the output limit or calls a tool
     */
    public Summary summarize(List<AgentMessage> messages, List<AgentMessage> turnPrefix,
            @Nullable String previousSummary, @Nullable JsonNode previousDetails, @Nullable String instructions) {
        String focus = instructions == null || instructions.isBlank() ? "" : "\n\nAdditional focus: " + instructions;
        String text = previousSummary == null ? "No prior history." : previousSummary;
        Usage usage = Usage.EMPTY;
        if (!messages.isEmpty() || turnPrefix.isEmpty()) {
            AssistantMessage history = request(historyPrompt(messages, previousSummary) + focus, "Summarization");
            text = history.text();
            usage = history.usage();
        }
        if (!turnPrefix.isEmpty()) {
            AssistantMessage prefix = request(turnPrefixPrompt(turnPrefix) + focus, "Turn prefix summarization");
            text += "\n\n---\n\n**Turn Context (split turn):**\n\n" + prefix.text();
            usage = usage.plus(prefix.usage());
        }
        CompactionDetails.Collected collected =
                details.collect(Stream.concat(messages.stream(), turnPrefix.stream()).toList(), previousDetails);
        return new Summary(text + collected.text(), usage, collected.data());
    }

    /** The prompt for the history summary, or for updating the previous one. */
    private String historyPrompt(List<AgentMessage> messages, @Nullable String previousSummary) {
        String conversation = "<conversation>\n" + serialize(messages) + "\n</conversation>\n\n";
        return previousSummary == null
                ? conversation + prompts.summarize()
                : conversation + "<previous-summary>\n" + previousSummary + "\n</previous-summary>\n\n"
                        + prompts.update();
    }

    /** The prompt for the summary of a split turn's start. */
    private String turnPrefixPrompt(List<AgentMessage> messages) {
        return "# Conversation\n" + serialize(messages) + "\n\n# Instructions\n" + prompts.turnPrefix();
    }

    private static String serialize(List<AgentMessage> messages) {
        return ConversationText.serialize(SessionMessage.convertToLlm(messages));
    }

    /** Sends one summarization request and rejects responses that must not become a checkpoint. */
    private AssistantMessage request(String prompt, String label) {
        Context context = Context.of(prompts.system(), List.of(), List.of(UserMessage.of(prompt)));
        AssistantMessage response = ai.complete(model, context, options.withMaxTokens(null));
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
