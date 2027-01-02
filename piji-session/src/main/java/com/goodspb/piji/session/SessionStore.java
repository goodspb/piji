package com.goodspb.piji.session;

import java.util.List;

/**
 * Where sessions are kept. A store only ever appends: branching, compaction and labels are entries of their own,
 * and nothing written is changed later. Everything else about a session, such as its owner, title, listing and
 * deletion, is up to the application.
 *
 * <p>An entry can be stored as the text {@link SessionEntryCodec} makes of it, for example in a table with the
 * primary key {@code (session_id, position)}.
 */
public interface SessionStore {

    /**
     * Reads a session.
     *
     * @param sessionId the session
     * @return all its entries in the order they were written; empty if there is no such session
     */
    List<SessionEntry> load(String sessionId);

    /**
     * Adds entries to the end of a session, creating it if {@code position} is 0. Either all of them are written
     * or none. Throwing any exception means none were.
     *
     * @param sessionId the session
     * @param position how many entries the writer believes the session has
     * @param entries the new entries, in order
     * @throws SessionException if the session does not have exactly {@code position} entries, which means another
     *     writer got there first
     */
    void append(String sessionId, int position, List<SessionEntry> entries);
}
