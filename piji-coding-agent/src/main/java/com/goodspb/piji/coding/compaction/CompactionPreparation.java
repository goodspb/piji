package com.goodspb.piji.coding.compaction;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.coding.session.SessionContexts;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.coding.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.session.SessionMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * What a compaction will summarize and keep, Pi's {@code prepareCompaction}. Walking back from the newest message,
 * about {@code keepRecentTokens} are kept; the older messages since the last compaction are summarized.
 *
 * <p>The cut falls on a user or assistant message, never on a tool result, so a tool call stays with its result.
 * When it falls inside a turn (on an assistant message after the user message that started it), the turn is
 * <em>split</em>: the part of the turn before the cut is summarized separately as the turn's context.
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
        List<SessionEntry> entries = SessionContexts.contextEntries(path);
        // The newest compaction comes first in the context entries; an older one in its kept range adds nothing.
        CompactionEntry previous = !entries.isEmpty() && entries.getFirst() instanceof CompactionEntry c ? c : null;
        int start = previous == null ? 0 : 1;
        long tokensBefore = tokensBefore(path, entries);
        CutPoint cut = CutPoint.find(entries, start, entries.size(), keepRecentTokens);
        if (cut.firstKept() >= entries.size()) {
            return Optional.empty();
        }
        int historyEnd = cut.split() ? cut.turnStart() : cut.firstKept();
        List<AgentMessage> toSummarize = conversation(entries.subList(start, historyEnd));
        List<AgentMessage> turnPrefix = cut.split()
                ? conversation(entries.subList(cut.turnStart(), cut.firstKept()))
                : List.of();
        if (toSummarize.isEmpty() && turnPrefix.isEmpty()) {
            return Optional.empty();
        }
        var compacted = new ArrayList<AgentMessage>(toSummarize);
        compacted.addAll(turnPrefix);
        FileOperations files = FileOperations.of(compacted, previous == null ? null : previous.details());
        return Optional.of(new CompactionPreparation(entries.get(cut.firstKept()).id(), toSummarize, turnPrefix,
                cut.split(), tokensBefore, previous == null ? null : previous.summary(), files));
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
        return tokensBefore(path, SessionContexts.contextEntries(path));
    }

    private static long tokensBefore(List<SessionEntry> path, List<SessionEntry> entries) {
        var messages = new ArrayList<AgentMessage>();
        var sources = new ArrayList<SessionEntry>();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0 && entries.get(i) instanceof CompactionEntry) {
                continue;
            }
            for (AgentMessage message : SessionContexts.messages(entries.get(i))) {
                messages.add(message);
                sources.add(entries.get(i));
            }
        }
        ContextTokens.Estimate estimate = ContextTokens.estimate(messages);
        Integer measured = estimate.lastUsageIndex();
        if (measured != null && path.indexOf(sources.get(measured)) > lastCompaction(path)) {
            return estimate.tokens();
        }
        var llm = new ArrayList<com.goodspb.piji.ai.Message>();
        long tokens = 0;
        for (AgentMessage message : messages) {
            if (message instanceof LlmMessage(SystemMessage system)) {
                llm.add(system);
            } else {
                tokens += ContextTokens.estimate(message);
            }
        }
        Optional<SystemMessage> system = Transcripts.currentSystemMessage(llm);
        return tokens + system.map(s -> ContextTokens.estimate(AgentMessage.of(s))).orElse(0L);
    }

    private static int lastCompaction(List<SessionEntry> path) {
        for (int i = path.size() - 1; i >= 0; i--) {
            if (path.get(i) instanceof CompactionEntry) {
                return i;
            }
        }
        return -1;
    }

    /** The conversation messages of some context entries: no compactions and no system messages. */
    private static List<AgentMessage> conversation(List<SessionEntry> entries) {
        var messages = new ArrayList<AgentMessage>();
        for (SessionEntry entry : entries) {
            if (entry instanceof CompactionEntry) {
                continue;
            }
            for (AgentMessage message : SessionContexts.messages(entry)) {
                if (!(message instanceof LlmMessage(SystemMessage system))) {
                    messages.add(message);
                }
            }
        }
        return messages;
    }

    /**
     * Where to cut, Pi's {@code findCutPoint}.
     *
     * @param firstKept the index of the first entry to keep
     * @param turnStart for a split turn, the index of the entry that started the turn; otherwise -1
     * @param split whether the cut falls inside a turn
     */
    record CutPoint(int firstKept, int turnStart, boolean split) {

        /**
         * Finds the cut among the context entries from {@code start} (inclusive) to {@code end} (exclusive): walk
         * back from the newest entry adding up estimated sizes, and once {@code keepRecentTokens} is reached cut at
         * the nearest valid point at or after that entry. Entries just before the cut that add nothing to the
         * context, such as a model change, move with it.
         */
        static CutPoint find(List<SessionEntry> entries, int start, int end, int keepRecentTokens) {
            var cutPoints = new ArrayList<Integer>();
            for (int i = start; i < end; i++) {
                if (!(entries.get(i) instanceof CompactionEntry)
                        && SessionContexts.messages(entries.get(i)).stream().anyMatch(CutPoint::isCutPoint)) {
                    cutPoints.add(i);
                }
            }
            if (cutPoints.isEmpty()) {
                return new CutPoint(start, -1, false);
            }
            int cut = cutPoints.getFirst();
            long kept = 0;
            for (int i = end - 1; i >= start; i--) {
                long tokens = ContextTokens.sum(SessionContexts.messages(entries.get(i)));
                if (tokens == 0) {
                    continue;
                }
                kept += tokens;
                if (kept >= keepRecentTokens) {
                    int at = i;
                    // If the newest tool results alone exceed the budget, keep the call that made them.
                    cut = cutPoints.stream().filter(candidate -> candidate >= at).findFirst()
                            .orElse(cutPoints.getLast());
                    break;
                }
            }
            while (cut > start) {
                SessionEntry before = entries.get(cut - 1);
                if (before instanceof CompactionEntry || !SessionContexts.messages(before).isEmpty()) {
                    break;
                }
                cut--;
            }
            if (startsTurn(entries.get(cut))) {
                return new CutPoint(cut, -1, false);
            }
            int turnStart = -1;
            for (int i = cut; i >= start; i--) {
                if (startsTurn(entries.get(i))) {
                    turnStart = i;
                    break;
                }
            }
            return new CutPoint(cut, turnStart, turnStart != -1);
        }

        /** A message the context can start at: anything that begins a turn, or a reply. */
        private static boolean isCutPoint(AgentMessage message) {
            return startsTurn(message) || message instanceof LlmMessage(AssistantMessage assistant);
        }

        private static boolean startsTurn(SessionEntry entry) {
            return !(entry instanceof CompactionEntry)
                    && SessionContexts.messages(entry).stream().anyMatch(CutPoint::startsTurn);
        }

        /** User messages, and the application messages that stand in for one, begin a turn. */
        private static boolean startsTurn(AgentMessage message) {
            return switch (message) {
                case LlmMessage(UserMessage user) -> true;
                case LlmMessage(ToolResultMessage result) -> false;
                case SessionMessage.CustomMessage custom -> true;
                case CodingMessage.BashExecution bash -> true;
                case SessionMessage.BranchSummary summary -> true;
                case SessionMessage.CompactionSummary summary -> true;
                default -> false;
            };
        }
    }
}
