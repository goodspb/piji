package com.goodspb.piji.ai.internal;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.AnthropicClientImpl;
import com.anthropic.core.ClientOptions;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.SseException;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.RetryPolicy;
import com.goodspb.piji.ai.StopReason;
import java.net.http.HttpClient;
import java.util.Objects;
import java.util.function.Supplier;

/** Runs one streaming Messages request through the Anthropic SDK and feeds its events to a stream. */
public final class AnthropicRunner {

    /** The provider name used in error messages. */
    static final String NAME = "Anthropic";

    private AnthropicRunner() {}

    /** Holds the client that requests derive theirs from; loaded on first use. */
    private static final class BaseClient {
        static final AnthropicClient INSTANCE = new AnthropicClientImpl(ClientOptions.builder()
                .httpClient(new AnthropicTransport(Http.sharedClient(), CancellationToken.create(), RetryPolicy.NONE))
                // Retry follows the request's policy instead.
                .maxRetries(0)
                .build());
    }

    /**
     * Runs the request on the calling thread; call it from the provider's own thread. Never throws.
     *
     * @param stream the stream to feed and end
     * @param client the HTTP client
     * @param model the requested model
     * @param retry how failures before the response are retried
     * @param params builds the request; a {@link ProviderException} it throws ends the stream with that error
     */
    public static void run(
            AssistantStream stream,
            HttpClient client,
            Model model,
            RetryPolicy retry,
            Supplier<MessageCreateParams> params) {
        try {
            read(stream, client, model, retry, params.get());
        } catch (ProviderException e) {
            fail(stream, e);
        } catch (SseException e) {
            fail(stream, new ProviderException(streamError(e)));
        } catch (AnthropicIoException e) {
            Throwable cause = Objects.requireNonNullElse(e.getCause(), e);
            if (cause instanceof InterruptedException) {
                stream.error(StopReason.ABORTED, "Request was aborted");
            } else {
                stream.fail(cause);
            }
        } catch (AnthropicException e) {
            fail(stream, new ProviderException("Could not read the Anthropic response: " + e.getMessage()));
        } catch (Throwable e) {
            // Errors too: the SDK throws them when a dependency or, in a native image, reflection metadata is
            // missing, and a stream that nobody ends blocks its reader forever.
            stream.fail(e);
        } finally {
            // A cancel that interrupted this thread after the last read must not leak further.
            Thread.interrupted();
        }
    }

    private static void read(
            AssistantStream stream, HttpClient client, Model model, RetryPolicy retry, MessageCreateParams params) {
        CancellationToken cancel = stream.cancellation();
        var transport = new AnthropicTransport(client, cancel, retry);
        AnthropicClient sdk = BaseClient.INSTANCE.withOptions(
                options -> options.httpClient(transport).baseUrl(baseUrl(model.baseUrl())));
        Thread reader = Thread.currentThread();
        try (StreamResponse<RawMessageStreamEvent> response = sdk.messages().createStreaming(params)) {
            // Interrupting the reader unblocks a pending read; the body is closed on the way out.
            var registration = cancel.onCancel(reader::interrupt);
            try {
                var events = new AnthropicEvents(stream, model);
                var iterator = response.stream().iterator();
                while (!cancel.isCancelled() && iterator.hasNext()) {
                    events.accept(iterator.next());
                }
                if (cancel.isCancelled()) {
                    stream.error(StopReason.ABORTED, "Request was aborted");
                    return;
                }
                events.finish();
            } finally {
                registration.close();
            }
        }
    }

    /**
     * Accepts base URLs with or without a trailing slash or {@code /v1}, which the SDK adds itself.
     *
     * @param baseUrl the model's base URL
     * @return the base URL for the SDK
     */
    static String baseUrl(String baseUrl) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return base.endsWith("/v1") ? base.substring(0, base.length() - 3) : base;
    }

    private static void fail(AssistantStream stream, ProviderException e) {
        if (stream.isCancelled()) {
            stream.fail(e);
        } else {
            stream.error(StopReason.ERROR, Objects.requireNonNullElse(e.getMessage(), NAME + " request failed"));
        }
    }

    /** Formats an in-stream {@code error} event, such as an overload after the response started. */
    private static String streamError(SseException e) {
        String type = e.type().map(value -> " (" + value.asString() + ")").orElse("");
        return "Anthropic stream error" + type + ": " + e.apiMessage().orElse("no details given");
    }
}
