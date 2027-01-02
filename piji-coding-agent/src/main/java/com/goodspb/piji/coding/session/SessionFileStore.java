package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.SessionEntry;
import com.goodspb.piji.session.SessionEntry.MessageEntry;
import com.goodspb.piji.session.SessionException;
import com.goodspb.piji.session.SessionStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * One session in one JSONL file. The file is created only once the session holds a user or assistant message;
 * until then the lines wait in memory. After that every entry is appended as one line.
 */
final class SessionFileStore implements SessionStore {

    private final Path file;
    private final String sessionId;
    private final List<SessionEntry> loaded;
    /** The lines not written yet, starting with the header; empty once the file exists. */
    private final List<String> pending;
    private int size;

    private SessionFileStore(Path file, String sessionId, List<SessionEntry> loaded, List<String> pending) {
        this.file = file;
        this.sessionId = sessionId;
        this.loaded = List.copyOf(loaded);
        this.pending = new ArrayList<>(pending);
        this.size = loaded.size();
    }

    /** A session whose file does not exist yet. */
    static SessionFileStore create(Path file, SessionHeader header) {
        return new SessionFileStore(file, header.id(), List.of(), List.of(headerLine(header)));
    }

    /** A new session in an empty file, which gets its header right away. */
    static SessionFileStore initialize(Path file, SessionHeader header) {
        SessionFiles.overwrite(file, List.of(headerLine(header)));
        return new SessionFileStore(file, header.id(), List.of(), List.of());
    }

    /** A session read from its file. */
    static SessionFileStore opened(Path file, SessionManager.Loaded session) {
        return new SessionFileStore(file, session.header().id(), session.entries(), List.of());
    }

    @Override
    public List<SessionEntry> load(String id) {
        return sessionId.equals(id) ? loaded : List.of();
    }

    @Override
    public synchronized void append(String id, int position, List<SessionEntry> entries) {
        if (!sessionId.equals(id) || position != size) {
            throw new SessionException("Cannot add entry " + position + " of session " + id + " to " + file
                    + ", which holds " + size + " entries of session " + sessionId);
        }
        List<String> lines = entries.stream().map(CodingMessageJson.ENTRIES::write).toList();
        if (pending.isEmpty()) {
            SessionFiles.append(file, lines);
        } else if (entries.stream().anyMatch(SessionFileStore::isConversation)) {
            var all = new ArrayList<>(pending);
            all.addAll(lines);
            SessionFiles.writeNew(file, all);
            pending.clear();
        } else {
            pending.addAll(lines);
        }
        size += entries.size();
    }

    private static boolean isConversation(SessionEntry entry) {
        return entry instanceof MessageEntry(var id, var parent, var time, LlmMessage(var message))
                && (message instanceof UserMessage || message instanceof AssistantMessage);
    }

    private static String headerLine(SessionHeader header) {
        return SessionJson.line(SessionJson.encode(header));
    }
}
