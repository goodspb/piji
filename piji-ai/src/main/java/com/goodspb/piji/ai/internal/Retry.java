package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.RetryPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Sends a request with retries, following pi's {@code retryProviderRequest}. Only getting the response
 * headers is retried; once the body is being read, a failure ends the stream.
 */
public final class Retry {

    /** The longest backoff wait when the provider asks for none. */
    static final Duration MAX_BACKOFF = Duration.ofSeconds(8);

    private Retry() {}

    /**
     * Sends the request, retrying retryable failures as the policy allows. Waits end early when the token is
     * cancelled.
     *
     * @param client the HTTP client
     * @param request the request; sent again unchanged on each retry
     * @param cancel cancels the request and any wait
     * @param providerName the provider name used in error messages
     * @param policy the retry policy
     * @return the response, with a 2xx status
     * @throws ProviderException if the last attempt failed with an error response, or a requested wait is
     *     longer than the policy accepts
     * @throws IOException if the last attempt failed to connect or send
     * @throws InterruptedException if the thread was interrupted
     * @throws CancellationException if the token was cancelled
     */
    public static HttpResponse<InputStream> send(
            HttpClient client, HttpRequest request, CancellationToken cancel, String providerName, RetryPolicy policy)
            throws IOException, InterruptedException {
        for (int retry = 0; ; retry++) {
            try {
                return Http.send(client, request, cancel, providerName);
            } catch (ProviderException e) {
                if (cancel.isCancelled() || !e.retryable() || retry >= policy.maxRetries()) {
                    throw e;
                }
                sleep(delay(e, retry, policy), cancel);
            } catch (IOException e) {
                // A failure without a response, such as a refused connection or a reset.
                if (cancel.isCancelled() || retry >= policy.maxRetries()) {
                    throw e;
                }
                sleep(backoff(retry, policy), cancel);
            }
        }
    }

    /** The wait the provider asked for, if acceptable, else exponential backoff. */
    static Duration delay(ProviderException e, int retry, RetryPolicy policy) {
        @Nullable Duration requested = e.retryAfter();
        if (requested == null) {
            return backoff(retry, policy);
        }
        Duration max = policy.maxServerDelay();
        if (!max.isZero() && requested.compareTo(max) > 0) {
            throw new ProviderException(
                    "Server requested " + ceilSeconds(requested) + "s retry delay (max: " + ceilSeconds(max) + "s). "
                            + e.getMessage(),
                    e.status(), requested, false);
        }
        return requested;
    }

    /** {@code initialDelay} doubled per retry, capped at 8 seconds, minus up to a quarter at random. */
    static Duration backoff(int retry, RetryPolicy policy) {
        long base = policy.initialDelay().toMillis() << Math.min(retry, 30);
        long capped = Math.min(base, MAX_BACKOFF.toMillis());
        double jitter = 1 - ThreadLocalRandom.current().nextDouble() * 0.25;
        return Duration.ofMillis((long) (capped * jitter));
    }

    private static long ceilSeconds(Duration duration) {
        return (duration.toMillis() + 999) / 1000;
    }

    private static void sleep(Duration delay, CancellationToken cancel) throws InterruptedException {
        var wake = new CountDownLatch(1);
        var registration = cancel.onCancel(wake::countDown);
        try {
            wake.await(delay.toMillis(), TimeUnit.MILLISECONDS);
        } finally {
            registration.close();
        }
        if (cancel.isCancelled()) {
            throw new CancellationException("Request was aborted");
        }
    }
}
