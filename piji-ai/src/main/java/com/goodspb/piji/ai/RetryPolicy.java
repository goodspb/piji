package com.goodspb.piji.ai;

import java.time.Duration;
import java.util.Objects;

/**
 * How a provider retries a request that failed before any of the response arrived. Retried are connection
 * failures and the statuses 408, 409, 429 and 5xx (Anthropic's {@code overloaded_error} is 529), unless the
 * provider says otherwise in an {@code x-should-retry} header. Once the response has started, nothing is
 * retried.
 *
 * <p>Between attempts a provider waits as long as its {@code retry-after-ms} or {@code retry-after} header
 * asks, else {@code initialDelay} doubled per retry up to 8 seconds, minus up to a quarter at random.
 *
 * @param maxRetries the retries after the first attempt; 0 disables retrying
 * @param initialDelay the wait before the first retry when the provider asks for none
 * @param maxServerDelay the longest wait a provider may ask for; a longer request fails at once, so that a
 *     daily quota does not block the caller for hours. {@link Duration#ZERO} accepts any wait
 */
public record RetryPolicy(int maxRetries, Duration initialDelay, Duration maxServerDelay) {

    /** Three retries starting at half a second, accepting waits of up to a minute; pi's SDK defaults. */
    public static final RetryPolicy DEFAULT = new RetryPolicy(3, Duration.ofMillis(500), Duration.ofSeconds(60));

    /** No retries. */
    public static final RetryPolicy NONE = new RetryPolicy(0, Duration.ofMillis(500), Duration.ofSeconds(60));

    /**
     * Checks the values.
     *
     * @param maxRetries the retries after the first attempt
     * @param initialDelay the first backoff wait
     * @param maxServerDelay the longest accepted provider-requested wait
     * @throws IllegalArgumentException if a value is negative
     */
    public RetryPolicy {
        Objects.requireNonNull(initialDelay, "initialDelay");
        Objects.requireNonNull(maxServerDelay, "maxServerDelay");
        if (maxRetries < 0 || initialDelay.isNegative() || maxServerDelay.isNegative()) {
            throw new IllegalArgumentException("Retry values must not be negative");
        }
    }
}
