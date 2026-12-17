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

    /** Whether trying again may succeed. */
    private final boolean retryable;

    /**
     * Creates an exception for a failure that is not an HTTP error response.
     *
     * @param message what went wrong
     */
    public ProviderException(String message) {
        this(message, 0, null, false);
    }

    /**
     * Creates an exception for an HTTP error response.
     *
     * @param message what went wrong
     * @param status the HTTP status
     * @param retryAfter the delay the provider asked for, if any
     * @param retryable whether trying again may succeed
     */
    public ProviderException(String message, int status, @Nullable Duration retryAfter, boolean retryable) {
        super(message);
        this.status = status;
        this.retryAfter = retryAfter;
        this.retryable = retryable;
    }

    /**
     * Returns whether trying the request again may succeed.
     *
     * @return {@code true} for retryable statuses or when the provider said so
     */
    public boolean retryable() {
        return retryable;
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
