package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.RetryPolicy;
import com.goodspb.piji.ai.StopReason;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Runs one streaming request: sends it, feeds the server-sent events to a handler and ends the stream,
 * with an error if anything fails. Shared by the HTTP providers.
 */
public final class SseRunner {

    private SseRunner() {}

    /** Turns the events of one response into stream calls. */
    public interface Handler {

        /**
         * Handles one event.
         *
         * @param event the event
         * @return {@code false} to stop reading, {@code true} to go on
         * @throws ProviderException if the event reports an error or cannot be read
         */
        boolean accept(SseReader.SseEvent event);

        /**
         * Ends the stream after the last event.
         *
         * @throws ProviderException if the response was incomplete
         */
        void finish();
    }

    /**
     * Runs the request on the calling thread; call it from the provider's own thread. Never throws.
     *
     * @param stream the stream to feed and end
     * @param client the HTTP client
     * @param request builds the request; a {@link ProviderException} it throws ends the stream with that error
     * @param providerName the provider name used in error messages
     * @param retry how failures before the response are retried
     * @param handlers creates the handler for the response
     */
    public static void run(
            AssistantStream stream,
            HttpClient client,
            Supplier<HttpRequest> request,
            String providerName,
            RetryPolicy retry,
            Function<AssistantStream, Handler> handlers) {
        CancellationToken cancel = stream.cancellation();
        try {
            var response = Retry.send(client, request.get(), cancel, providerName, retry);
            Thread reader = Thread.currentThread();
            try (InputStream body = response.body();
                    var sse = new SseReader(body)) {
                // Closing the body and interrupting the reader both unblock a pending read.
                var registration = cancel.onCancel(() -> {
                    closeQuietly(body);
                    reader.interrupt();
                });
                try {
                    Handler handler = handlers.apply(stream);
                    SseReader.SseEvent event;
                    while ((event = sse.next()) != null && handler.accept(event)) {
                        // Keep reading.
                    }
                    if (cancel.isCancelled()) {
                        stream.error(StopReason.ABORTED, "Request was aborted");
                        return;
                    }
                    handler.finish();
                } finally {
                    registration.close();
                }
            }
        } catch (ProviderException e) {
            if (stream.isCancelled()) {
                stream.fail(e);
            } else {
                stream.error(StopReason.ERROR,
                        Objects.requireNonNullElse(e.getMessage(), providerName + " request failed"));
            }
        } catch (InterruptedException e) {
            stream.error(StopReason.ABORTED, "Request was aborted");
        } catch (Exception e) {
            stream.fail(e);
        } finally {
            // A cancel that interrupted this thread after the last read must not leak further.
            Thread.interrupted();
        }
    }

    private static void closeQuietly(InputStream body) {
        try {
            body.close();
        } catch (IOException e) {
            // The request is being cancelled; a failed close changes nothing.
        }
    }
}
