package com.goodspb.piji.session.compaction;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.ContextMessage;
import com.goodspb.piji.session.SessionMessage.CompactionSummary;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * What a compaction of a list of messages will summarize and keep. Walking back from the newest message, about
 * {@code keepRecentTokens} are kept; the older messages are summarized. A {@link CompactionSummary} at the head of
 * the list, after the system message if there is one, is the previous compaction: the new summary updates it.
 *
 * <p>The cut falls on a reply or on a message that starts a turn, never on a tool result, so a tool call stays with
 * its result. When it falls inside a turn, the turn is <em>split</em>: the part of the turn before the cut is
 * summarized separately as the turn's context.
 *
 * <p>A list is compacted in three steps: plan, {@linkplain Summarizer summarize}, {@linkplain #apply apply}.
 *
 * @param firstKept the index of the first message the context keeps
 * @param messagesToSummarize the messages folded into the summary, without system messages
 * @param turnPrefixMessages for a split turn, the messages of the turn before the cut; otherwise empty
 * @param tokensBefore the context size before compaction
 * @param previousSummary the summary of the previous compaction, which the new one updates, if any
 */
public record CompactionPlan(
        int firstKept,
        List<AgentMessage> messagesToSummarize,
        List<AgentMessage> turnPrefixMessages,
        long tokensBefore,
        @Nullable String previousSummary) {

    /**
     * Copies the lists.
     *
     * @param firstKept the index of the first message the context keeps
     * @param messagesToSummarize the messages folded into the summary
     * @param turnPrefixMessages the messages of a split turn before the cut
     * @param tokensBefore the context size before compaction
     * @param previousSummary the previous compaction's summary, if any
     */
    public CompactionPlan {
        messagesToSummarize = List.copyOf(messagesToSummarize);
        turnPrefixMessages = List.copyOf(turnPrefixMessages);
    }

    /**
     * Plans a compaction, measuring the context with {@link ContextTokens#contextSize(List)}.
     *
     * @param messages the context, oldest first
     * @param keepRecentTokens about how many tokens of the newest messages to keep
     * @return the plan, or empty when everything since the last compaction fits in what is kept
     */
    public static Optional<CompactionPlan> of(List<? extends AgentMessage> messages, int keepRecentTokens) {
        return of(messages, keepRecentTokens, ContextTokens.contextSize(messages));
    }

    /**
     * Plans a compaction of a context whose size is known.
     *
     * @param messages the context, oldest first
     * @param keepRecentTokens about how many tokens of the newest messages to keep
     * @param tokensBefore the context size
     * @return the plan, or empty when everything since the last compaction fits in what is kept
     */
    public static Optional<CompactionPlan> of(List<? extends AgentMessage> messages, int keepRecentTokens,
            long tokensBefore) {
        int previous = previousCompaction(messages);
        int start = previous + 1;
        int cut = cut(messages, start, keepRecentTokens);
        int turnStart = turnStart(messages, start, cut);
        List<AgentMessage> toSummarize = conversation(messages.subList(start, turnStart));
        List<AgentMessage> turnPrefix = conversation(messages.subList(turnStart, cut));
        if (toSummarize.isEmpty() && turnPrefix.isEmpty()) {
            return Optional.empty();
        }
        String previousSummary = previous >= 0 && messages.get(previous) instanceof CompactionSummary summary
                ? summary.summary() : null;
        return Optional.of(new CompactionPlan(cut, toSummarize, turnPrefix, tokensBefore, previousSummary));
    }

    /**
     * Whether the cut falls inside a turn.
     *
     * @return whether {@link #turnPrefixMessages()} has to be summarized separately
     */
    public boolean splitTurn() {
        return !turnPrefixMessages.isEmpty();
    }

    /**
     * Builds the compacted context: the current system message, the summary, then the kept messages. System
     * messages among the kept ones are left out, because the first message already includes them.
     *
     * @param messages the context this plan was made for; messages added to its end since then are kept
     * @param summary the summary text
     * @param timestamp when the summary was created, which tells older usage from usage of the new context
     * @return the new context
     */
    public List<AgentMessage> apply(List<? extends AgentMessage> messages, String summary, Instant timestamp) {
        var compacted = new ArrayList<AgentMessage>();
        Transcripts.currentSystemMessage(AgentMessage.llmMessages(messages))
                .ifPresent(system -> compacted.add(AgentMessage.of(system)));
        compacted.add(new CompactionSummary(summary, tokensBefore, timestamp));
        compacted.addAll(conversation(messages.subList(firstKept, messages.size())));
        return List.copyOf(compacted);
    }

    /** The index of the summary at the head of a context, or -1; only system messages may come before it. */
    static int previousCompaction(List<? extends AgentMessage> messages) {
        for (int i = 0; i < messages.size(); i++) {
            AgentMessage message = messages.get(i);
            if (message instanceof CompactionSummary) {
                return i;
            }
            if (!isSystem(message)) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * Walks back from the newest message adding up estimated sizes, and once {@code keepRecentTokens} is reached
     * cuts at the nearest valid point at or after that message.
     *
     * @return the index of the first message to keep; {@code start} when everything is kept
     */
    private static int cut(List<? extends AgentMessage> messages, int start, int keepRecentTokens) {
        var cutPoints = new ArrayList<Integer>();
        for (int i = start; i < messages.size(); i++) {
            if (isCutPoint(messages.get(i))) {
                cutPoints.add(i);
            }
        }
        if (cutPoints.isEmpty()) {
            return start;
        }
        long kept = 0;
        for (int i = messages.size() - 1; i >= start; i--) {
            long tokens = ContextTokens.estimate(messages.get(i));
            kept += tokens;
            if (tokens > 0 && kept >= keepRecentTokens) {
                int at = i;
                // If the newest tool results alone exceed the budget, keep the call that made them.
                return cutPoints.stream().filter(candidate -> candidate >= at).findFirst()
                        .orElse(cutPoints.getLast());
            }
        }
        return cutPoints.getFirst();
    }

    /** Where the turn that the cut falls into starts, or the cut itself when it does not split a turn. */
    private static int turnStart(List<? extends AgentMessage> messages, int start, int cut) {
        for (int i = Math.min(cut, messages.size() - 1); i >= start; i--) {
            if (startsTurn(messages.get(i))) {
                return i;
            }
        }
        return cut;
    }

    private static List<AgentMessage> conversation(List<? extends AgentMessage> messages) {
        return messages.stream().<AgentMessage>map(message -> message).filter(message -> !isSystem(message)).toList();
    }

    private static boolean isSystem(AgentMessage message) {
        return message instanceof LlmMessage(SystemMessage system);
    }

    /** A message the context can start at: anything that begins a turn, or a reply. */
    private static boolean isCutPoint(AgentMessage message) {
        return startsTurn(message) || message instanceof LlmMessage(AssistantMessage assistant);
    }

    /** User messages, and the application messages that stand in for one, begin a turn. */
    private static boolean startsTurn(AgentMessage message) {
        return message instanceof LlmMessage(UserMessage user) || message instanceof ContextMessage;
    }
}
