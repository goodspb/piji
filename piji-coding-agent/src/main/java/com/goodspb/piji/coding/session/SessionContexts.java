package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.session.SessionContext.ModelRef;
import com.goodspb.piji.coding.session.SessionEntry.BranchSummaryEntry;
import com.goodspb.piji.coding.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.coding.session.SessionEntry.CustomMessageEntry;
import com.goodspb.piji.coding.session.SessionEntry.MessageEntry;
import com.goodspb.piji.coding.session.SessionEntry.ModelChangeEntry;
import com.goodspb.piji.coding.session.SessionEntry.ThinkingLevelChangeEntry;
import com.goodspb.piji.session.SessionMessage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Resolves the branch that ends at a leaf into the agent's context, as Pi's {@code buildSessionContext} does.
 * Compaction uses {@link #contextEntries} and {@link #messages} to see which entry each context message comes from.
 */
public final class SessionContexts {

    private SessionContexts() {}

    /** The entries from the root down to the leaf; empty when the leaf is {@code null} or unknown. */
    static List<SessionEntry> path(Map<String, SessionEntry> byId, @Nullable String leafId) {
        var path = new ArrayList<SessionEntry>();
        Set<String> seen = new HashSet<>();
        SessionEntry current = leafId == null ? null : byId.get(leafId);
        // The seen set stops on a parent cycle in a damaged file.
        while (current != null && seen.add(current.id())) {
            path.addFirst(current);
            current = current.parentId() == null ? null : byId.get(current.parentId());
        }
        return path;
    }

    static SessionContext build(Map<String, SessionEntry> byId, @Nullable String leafId) {
        List<SessionEntry> path = path(byId, leafId);
        List<SessionEntry> entries = contextEntries(path);
        var messages = new ArrayList<AgentMessage>();
        for (int i = 0; i < entries.size(); i++) {
            // Only the newest compaction, at index zero, contributes; an older one can be kept because its id
            // lies inside the kept range.
            if (!(i > 0 && entries.get(i) instanceof CompactionEntry)) {
                messages.addAll(messages(entries.get(i)));
            }
        }
        ThinkingLevel thinking = ThinkingLevel.OFF;
        ModelRef model = null;
        for (SessionEntry entry : path) {
            switch (entry) {
                case ThinkingLevelChangeEntry e -> thinking = thinkingLevel(e.thinkingLevel(), thinking);
                case ModelChangeEntry e -> model = new ModelRef(e.provider(), e.modelId());
                case MessageEntry(var id, var parent, var time, LlmMessage(AssistantMessage a)) ->
                        model = new ModelRef(a.provider(), a.model());
                default -> { }
            }
        }
        return new SessionContext(messages, thinking, model);
    }

    /**
     * The entries of the context. After a compaction the list starts with the newest compaction entry, then
     * the kept entries before it from {@code firstKeptEntryId} on (minus system messages, which the
     * compaction's own system message replaces), then everything after it. An older compaction inside the kept
     * range stays in the list but adds nothing to the context.
     *
     * @param path the entries from the root down to the leaf
     * @return the entries whose messages make up the context, in order
     */
    public static List<SessionEntry> contextEntries(List<SessionEntry> path) {
        int compactionIndex = -1;
        for (int i = 0; i < path.size(); i++) {
            if (path.get(i) instanceof CompactionEntry) {
                compactionIndex = i;
            }
        }
        if (compactionIndex < 0) {
            return path;
        }
        var compaction = (CompactionEntry) path.get(compactionIndex);
        var result = new ArrayList<SessionEntry>();
        result.add(compaction);
        boolean kept = false;
        for (int i = 0; i < compactionIndex; i++) {
            SessionEntry entry = path.get(i);
            kept |= entry.id().equals(compaction.firstKeptEntryId());
            if (kept && !isSystemMessage(entry)) {
                result.add(entry);
            }
        }
        result.addAll(path.subList(compactionIndex + 1, path.size()));
        return result;
    }

    /**
     * What one entry adds to the context; state entries add nothing.
     *
     * @param entry the entry
     * @return its messages
     */
    public static List<AgentMessage> messages(SessionEntry entry) {
        return switch (entry) {
            case MessageEntry e -> List.of(e.message());
            case CustomMessageEntry e -> List.of(new SessionMessage.CustomMessage(
                    e.customType(), e.content(), e.display(), e.details(), e.timestamp()));
            case BranchSummaryEntry e -> e.summary().isEmpty() ? List.of()
                    : List.of(new SessionMessage.BranchSummary(e.summary(), e.fromId(), e.timestamp()));
            case CompactionEntry e -> {
                var summary = new SessionMessage.CompactionSummary(e.summary(), e.tokensBefore(), e.timestamp());
                yield e.systemMessage() == null ? List.of(summary)
                        : List.of(AgentMessage.of(e.systemMessage()), summary);
            }
            default -> List.of();
        };
    }

    private static boolean isSystemMessage(SessionEntry entry) {
        return entry instanceof MessageEntry(var id, var parent, var time, LlmMessage(SystemMessage s));
    }

    private static ThinkingLevel thinkingLevel(String name, ThinkingLevel current) {
        try {
            return ThinkingLevel.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return current;
        }
    }
}
