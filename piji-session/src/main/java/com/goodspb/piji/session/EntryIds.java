package com.goodspb.piji.session;

import java.util.Set;
import java.util.UUID;

/** Entry ids, generated as Pi does. */
final class EntryIds {

    private EntryIds() {}

    /** Eight hex digits not yet used; a full UUID in the unlikely case of a hundred collisions. */
    static String next(Set<String> used) {
        for (int i = 0; i < 100; i++) {
            String id = UUID.randomUUID().toString().substring(0, 8);
            if (!used.contains(id)) {
                return id;
            }
        }
        return UUID.randomUUID().toString();
    }
}
