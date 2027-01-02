package com.goodspb.piji.session.compaction;

import java.io.Serial;

/** A compaction that could not produce a summary; the session is left unchanged. */
public final class CompactionException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message what went wrong, shown to the user
     */
    public CompactionException(String message) {
        super(message);
    }
}
