package com.goodspb.piji.coding.compaction;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.session.SessionContexts;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.coding.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.session.ContextMessage;
import com.goodspb.piji.session.compaction.CompactionPlan;
import com.goodspb.piji.session.compaction.ContextTokens;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * What a compaction of a session's branch will summarize and keep, Pi's {@code prepareCompaction}: a
 * {@link CompactionPlan} for the messages of the branch, with the cut given as a session entry.
 *
 * @param firstKeptEntryId the first entry the context keeps
 * @param messagesToSummarize the messages folded into the summary, without system messages
 * @param turnPrefixMessages for a split turn, the messages of the turn before the cut; otherwise empty
 * @param splitTurn whether the cut falls inside a turn
 * @param tokensBefore the context size before compaction
 * @param previousSummary the summary of the previous compaction, which the new one updates, if any
 * @param fileOperations the files read and modified by the summarized messages and earlier compactions
 */
public record CompactionPreparation(
        String firstKeptEntryId,
        List<AgentMessage> messagesToSummarize,
        List<AgentMessage> turnPrefixMessages,
        boolean splitTurn,
        long tokensBefore,
        @Nullable String previousSummary,
        FileOperations fileOperations) {

    /**
     * Copies the lists.
     *
     * @param firstKeptEntryId the first entry the context keeps
     * @param messagesToSummarize the messages folded into the summary
     * @param turnPrefixMessages the messages of a split turn before the cut
     * @param splitTurn whether the cut falls inside a turn
     * @param tokensBefore the context size before compaction
     * @param previousSummary the previous compaction's summary, if any
     * @param fileOperations the files read and modified
     */
    public CompactionPreparation {
        messagesToSummarize = List.copyOf(messagesToSummarize);
        turnPrefixMessages = List.copyOf(turnPrefixMessages);
    }

    /**
     * Prepares a compaction of a branch.
     *
     * @param path the branch, from the root down to the leaf
     * @param keepRecentTokens about how many tokens of the newest messages to keep
     * @return the preparation, or empty when there is nothing to compact: the branch already ends in a
     *     compaction, or everything since the last one fits in what is kept
     */
    public static Optional<CompactionPreparation> prepare(List<SessionEntry> path, int keepRecentTokens) {
        if (!path.isEmpty() && path.getLast() instanceof CompactionEntry) {
            return Optional.empty();
        }
        BranchMessages branch = BranchMessages.of(path);
        return CompactionPlan.of(branch.messages(), keepRecentTokens, branch.tokens())
                .map(plan -> of(branch, plan));
    }

    /**
     * The size of a branch's context, Pi's {@code estimateProjectedContextTokens}. The newest response's usage
     * measures it only if that response came after the last compaction; otherwise every message is estimated,
     * with the current system message.
     *
     * @param path the branch, from the root down to the leaf
     * @return the estimated context tokens
     */
    public static long contextTokens(List<SessionEntry> path) {
        return BranchMessages.of(path).tokens();
    }

    private static CompactionPreparation of(BranchMessages branch, CompactionPlan plan) {
        List<SessionEntry> entries = branch.entries();
        int cut = branch.sources().get(plan.firstKept());
        int firstKept = cut;
        // Entries just before the cut that add nothing to the context, such as a model change, move with it.
        while (firstKept > 0 && !(entries.get(firstKept - 1) instanceof CompactionEntry)
                && SessionContexts.messages(entries.get(firstKept - 1)).isEmpty()) {
            firstKept--;
        }
        List<AgentMessage> toSummarize = plan.messagesToSummarize();
        List<AgentMessage> turnPrefix = plan.turnPrefixMessages();
        if (firstKept < cut && !plan.splitTurn()) {
            // As in Pi, a cut that moved onto such an entry counts as inside the turn before it.
            int turnStart = lastTurnStart(toSummarize);
            turnPrefix = toSummarize.subList(turnStart, toSummarize.size());
            toSummarize = toSummarize.subList(0, turnStart);
        }
        // The newest compaction comes first in the context entries.
        var previous = entries.getFirst() instanceof CompactionEntry compaction ? compaction.details() : null;
        var compacted = new ArrayList<>(toSummarize);
        compacted.addAll(turnPrefix);
        return new CompactionPreparation(entries.get(firstKept).id(), toSummarize, turnPrefix,
                !turnPrefix.isEmpty(), plan.tokensBefore(), plan.previousSummary(),
                FileOperations.of(compacted, previous));
    }

    /** The index of the last message that starts a turn, or the size of the list when none does. */
    private static int lastTurnStart(List<AgentMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof LlmMessage(UserMessage user) || messages.get(i) instanceof ContextMessage) {
                return i;
            }
        }
        return messages.size();
    }

    /**
     * The context of a branch as messages that know which entry they come from.
     *
     * @param entries the entries of the context
     * @param messages the messages they add to it
     * @param sources for each message, the index of its entry
     * @param firstNew the index of the first message after the last compaction
     */
    private record BranchMessages(List<SessionEntry> entries, List<AgentMessage> messages, List<Integer> sources,
            int firstNew) {

        static BranchMessages of(List<SessionEntry> path) {
            List<SessionEntry> entries = SessionContexts.contextEntries(path);
            int newEntries = 0;
            while (newEntries < path.size()
                    && !(path.get(path.size() - 1 - newEntries) instanceof CompactionEntry)) {
                newEntries++;
            }
            var messages = new ArrayList<AgentMessage>();
            var sources = new ArrayList<Integer>();
            int firstNew = 0;
            for (int i = 0; i < entries.size(); i++) {
                if (i == entries.size() - newEntries) {
                    firstNew = messages.size();
                }
                // An older compaction in the newest one's kept range adds nothing.
                if (i > 0 && entries.get(i) instanceof CompactionEntry) {
                    continue;
                }
                for (AgentMessage message : SessionContexts.messages(entries.get(i))) {
                    messages.add(message);
                    sources.add(i);
                }
            }
            return new BranchMessages(entries, messages, sources, newEntries == 0 ? messages.size() : firstNew);
        }

        long tokens() {
            return ContextTokens.contextSize(messages, firstNew);
        }
    }
}
