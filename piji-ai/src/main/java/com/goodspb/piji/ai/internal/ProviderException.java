package com.goodspb.piji.ai.internal;

import java.time.Duration;
import org.jspecify.annotations.Nullable;

/** A provider request failed; the message is meant for the user and says what the provider reported. */
public final class ProviderException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** The HTTP status, or 0 when the failure was not an HTTP error response. */
    private final int status;

    /** The delay the provider asked for before a retry, if any. */
    private final transient @Nullable Duration retryAfter;

    /**
     * Creates an exception for a failure that is not an HTTP error response.
     *
     * @param message what went wrong
     */
    public ProviderException(String message) {
        this(message, 0, null);
    }

    /**
     * Creates an exception for an HTTP error response.
     *
     * @param message what went wrong
     * @param status the HTTP status
     * @param retryAfter the delay the provider asked for, if any
     */
    public ProviderException(String message, int status, @Nullable Duration retryAfter) {
        super(message);
        this.status = status;
        this.retryAfter = retryAfter;
    }

    /**
     * Returns the HTTP status.
     *
     * @return the status, or 0 when the failure was not an HTTP error response
     */
    public int status() {
        return status;
    }

    /**
     * Returns the delay the provider asked for before a retry.
     *
     * @return the delay, or {@code null} if none was given
     */
    public @Nullable Duration retryAfter() {
        return retryAfter;
    }
}
