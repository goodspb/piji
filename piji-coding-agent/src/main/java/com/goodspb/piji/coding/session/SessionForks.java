package com.goodspb.piji.coding.session;

import com.goodspb.piji.coding.session.SessionEntry.BranchSummaryEntry;
import com.goodspb.piji.coding.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.coding.session.SessionEntry.CustomEntry;
import com.goodspb.piji.coding.session.SessionEntry.CustomMessageEntry;
import com.goodspb.piji.coding.session.SessionEntry.LabelEntry;
import com.goodspb.piji.coding.session.SessionEntry.MessageEntry;
import com.goodspb.piji.coding.session.SessionEntry.ModelChangeEntry;
import com.goodspb.piji.coding.session.SessionEntry.ThinkingLevelChangeEntry;
import com.goodspb.piji.coding.session.SessionEntry.UnknownEntry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/** Prepares the branch a fork keeps, as Pi's {@code createBranchedSession} does. */
final class SessionForks {

    private SessionForks() {}

    /**
     * Drops the label entries of a branch and links each remaining entry to the one before it. Labels are
     * written again afterwards from the resolved labels; a compaction whose first kept entry was a label now
     * points at the entry that followed the label.
     */
    static List<SessionEntry> withoutLabels(List<SessionEntry> path) {
        var result = new ArrayList<SessionEntry>();
        Map<String, String> replacementForLabel = new HashMap<>();
        var pendingLabels = new ArrayList<String>();
        String parent = null;
        for (SessionEntry entry : path) {
            if (entry instanceof LabelEntry) {
                pendingLabels.add(entry.id());
                continue;
            }
            for (String label : pendingLabels) {
                replacementForLabel.put(label, entry.id());
            }
            pendingLabels.clear();
            result.add(withParent(entry, parent, replacementForLabel));
            parent = entry.id();
        }
        return result;
    }

    private static SessionEntry withParent(
            SessionEntry entry, @Nullable String parent, Map<String, String> replacementForLabel) {
        return switch (entry) {
            case MessageEntry e -> new MessageEntry(e.id(), parent, e.timestamp(), e.message());
            case ThinkingLevelChangeEntry e ->
                    new ThinkingLevelChangeEntry(e.id(), parent, e.timestamp(), e.thinkingLevel());
            case ModelChangeEntry e -> new ModelChangeEntry(e.id(), parent, e.timestamp(), e.provider(), e.modelId());
            case CompactionEntry e -> new CompactionEntry(e.id(), parent, e.timestamp(), e.summary(),
                    replacementForLabel.getOrDefault(e.firstKeptEntryId(), e.firstKeptEntryId()), e.tokensBefore(),
                    e.systemMessage(), e.details());
            case BranchSummaryEntry e -> new BranchSummaryEntry(e.id(), parent, e.timestamp(), e.fromId(), e.summary());
            case CustomEntry e -> new CustomEntry(e.id(), parent, e.timestamp(), e.customType(), e.data());
            case CustomMessageEntry e -> new CustomMessageEntry(e.id(), parent, e.timestamp(), e.customType(),
                    e.content(), e.details(), e.display());
            case LabelEntry e -> new LabelEntry(e.id(), parent, e.timestamp(), e.targetId(), e.label());
            case UnknownEntry e -> {
                ObjectNode raw = (ObjectNode) e.raw().deepCopy();
                if (parent == null) {
                    raw.putNull("parentId");
                } else {
                    raw.put("parentId", parent);
                }
                yield new UnknownEntry(e.id(), parent, e.timestamp(), e.type(), raw);
            }
        };
    }
}
