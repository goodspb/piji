package com.goodspb.piji.coding.session;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A node of {@link SessionManager#tree()}.
 *
 * @param entry the entry
 * @param children the entries whose parent is this one, oldest first
 * @param label the entry's current bookmark label, if any
 */
public record SessionTreeNode(SessionEntry entry, List<SessionTreeNode> children, @Nullable String label) {

    /** Copies the children. */
    public SessionTreeNode {
        children = List.copyOf(children);
    }
}
