package com.goodspb.piji.session;

import java.io.Serial;

/** A session could not be read, written or used. */
public final class SessionException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Creates the exception.
     *
     * @param message what went wrong, naming the session or file
     */
    public SessionException(String message) {
        super(message);
    }

    /**
     * Creates the exception with a cause.
     *
     * @param message what went wrong, naming the session or file
     * @param cause the underlying error
     */
    public SessionException(String message, Throwable cause) {
        super(message, cause);
    }
}
