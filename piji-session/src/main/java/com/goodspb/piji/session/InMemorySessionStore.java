package com.goodspb.piji.session;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Keeps sessions in memory until the program ends. Safe for use by several threads. */
public final class InMemorySessionStore implements SessionStore {

    private final Map<String, List<SessionEntry>> sessions = new HashMap<>();

    /** Creates an empty store. */
    public InMemorySessionStore() {}

    @Override
    public synchronized List<SessionEntry> load(String sessionId) {
        return List.copyOf(sessions.getOrDefault(sessionId, List.of()));
    }

    @Override
    public synchronized void append(String sessionId, int position, List<SessionEntry> entries) {
        int size = sessions.getOrDefault(sessionId, List.of()).size();
        if (size != position) {
            throw new SessionException("Session " + sessionId + " has " + size + " entries, not " + position
                    + ": another writer changed it");
        }
        sessions.computeIfAbsent(sessionId, id -> new ArrayList<>()).addAll(entries);
    }
}
