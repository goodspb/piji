package com.goodspb.piji.coding.session;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * The first line of a session file.
 *
 * @param version the format version; piji writes and reads {@value SessionManager#CURRENT_VERSION}
 * @param id the session id, a UUIDv7
 * @param timestamp when the session was created
 * @param cwd the working directory the session belongs to
 * @param parentSession the session file this one was forked from, if any
 */
public record SessionHeader(int version, String id, Instant timestamp, String cwd, @Nullable String parentSession) {}
