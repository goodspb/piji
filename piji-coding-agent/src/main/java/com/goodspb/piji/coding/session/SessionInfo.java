package com.goodspb.piji.coding.session;

import java.nio.file.Path;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * A summary of one session file, for listing and choosing sessions.
 *
 * @param path the session file
 * @param id the session id
 * @param cwd the working directory recorded in the header
 * @param parentSessionPath the session file this one was forked from, if any
 * @param created when the session was created
 * @param modified the time of the last user or assistant message, or {@code created} if there is none
 * @param messageCount how many message entries the file holds, on every branch
 * @param firstMessage the text of the first user message, or {@code (no messages)}
 * @param allMessagesText the text of every user and assistant message, joined by spaces, for searching
 */
public record SessionInfo(
        Path path,
        String id,
        String cwd,
        @Nullable String parentSessionPath,
        Instant created,
        Instant modified,
        int messageCount,
        String firstMessage,
        String allMessagesText) {}
