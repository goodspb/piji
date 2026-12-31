package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.RetryPolicy;
import com.goodspb.piji.ai.StopReason;
import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.core.http.HttpResponse;
import com.openai.core.http.StreamResponse;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIIoException;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseStreamEvent;
import java.io.IOException;
import java.net.http.HttpClient;
import java.util.Objects;
import java.util.function.Supplier;

/** Runs streaming requests through the OpenAI SDK and feeds their events to a stream. */
public final class OpenAiRunner {

    private static final String COMPLETIONS = "OpenAI-compatible";
    private static final String RESPONSES = "OpenAI Responses";

    private OpenAiRunner() {}

    /** Holds the client that requests derive theirs from; loaded on first use. */
    private static final class BaseClient {
        static final OpenAIClient INSTANCE = new OpenAIClientImpl(ClientOptions.builder()
                .httpClient(new OpenAiTransport(
                        Http.sharedClient(), CancellationToken.none(), RetryPolicy.NONE, COMPLETIONS))
                // Retry follows the request's policy instead.
                .maxRetries(0)
                // The SDK refuses to send without a key, which local servers do not need. So it gets a stand-in
                // that is never sent, and requests carry their own authorization header.
                .apiKey("unused")
                .removeHeaders("Authorization")
                .build());
    }

    /** Sends a request with a client and reads the response into the stream, without ending it on failure. */
    private interface Exchange {
        void run(OpenAIClient client) throws IOException;
    }

    /**
     * Runs a Chat Completions request on the calling thread; call it from the provider's own thread. Never
     * throws.
     *
     * <p>The SDK's own event stream fails on any chunk with an {@code error} key, even a {@code null} one, which
     * some compatible servers send. So the response is read here, and only its chunks are parsed by the SDK.
     *
     * @param stream the stream to feed and end
     * @param client the HTTP client
     * @param model the requested model
     * @param retry how failures before the response are retried
     * @param params builds the request; a {@link ProviderException} it throws ends the stream with that error
     */
    public static void completions(
            AssistantStream stream,
            HttpClient client,
            Model model,
            RetryPolicy retry,
            Supplier<ChatCompletionCreateParams> params) {
        run(stream, client, model, retry, COMPLETIONS, sdk -> {
            var request = params.get();
            try (HttpResponse response = sdk.chat().completions().withRawResponse().createStreaming(request);
                    var sse = new SseReader(response.body())) {
                read(stream, () -> {
                    var events = new OpenAiEvents(stream, model);
                    SseReader.SseEvent event;
                    while ((event = sse.next()) != null && events.accept(event)) {
                        // Keep reading.
                    }
                    return events::finish;
                });
            }
        });
    }

    /**
     * Runs a Responses request on the calling thread; call it from the provider's own thread. Never throws.
     *
     * @param stream the stream to feed and end
     * @param client the HTTP client
     * @param model the requested model
     * @param retry how failures before the response are retried
     * @param params builds the request; a {@link ProviderException} it throws ends the stream with that error
     */
    public static void responses(
            AssistantStream stream,
            HttpClient client,
            Model model,
            RetryPolicy retry,
            Supplier<ResponseCreateParams> params) {
        run(stream, client, model, retry, RESPONSES, sdk -> {
            var request = params.get();
            try (StreamResponse<ResponseStreamEvent> response = sdk.responses().createStreaming(request)) {
                read(stream, () -> {
                    var events = new ResponsesEvents(stream, model);
                    var iterator = response.stream().iterator();
                    while (!stream.isCancelled() && iterator.hasNext()) {
                        events.accept(iterator.next());
                    }
                    return events::finish;
                });
            }
        });
    }

    private static void run(
            AssistantStream stream, HttpClient client, Model model, RetryPolicy retry, String name, Exchange exchange) {
        try {
            var transport = new OpenAiTransport(client, stream.cancellation(), retry, name);
            exchange.run(BaseClient.INSTANCE.withOptions(
                    options -> options.httpClient(transport).baseUrl(model.baseUrl())));
        } catch (ProviderException e) {
            fail(stream, name, e);
        } catch (OpenAIIoException e) {
            Throwable cause = Objects.requireNonNullElse(e.getCause(), e);
            if (cause instanceof InterruptedException) {
                stream.error(StopReason.ABORTED, "Request was aborted");
            } else {
                stream.fail(cause);
            }
        } catch (OpenAIException e) {
            fail(stream, name, new ProviderException("Could not read the " + name + " response: " + e.getMessage()));
        } catch (Throwable e) {
            // Errors too: the SDK throws them when a dependency or, in a native image, reflection metadata is
            // missing, and a stream that nobody ends blocks its reader forever.
            stream.fail(e);
        } finally {
            // A cancel that interrupted this thread after the last read must not leak further.
            Thread.interrupted();
        }
    }

    /** Reads events until the response ends, and returns what ends the stream. */
    private interface Reading {
        Runnable run() throws IOException;
    }

    private static void read(AssistantStream stream, Reading reading) throws IOException {
        Thread reader = Thread.currentThread();
        // Interrupting the reader unblocks a pending read; the caller closes the body.
        var registration = stream.cancellation().onCancel(reader::interrupt);
        try {
            Runnable finish = reading.run();
            if (stream.isCancelled()) {
                stream.error(StopReason.ABORTED, "Request was aborted");
            } else {
                finish.run();
            }
        } finally {
            registration.close();
        }
    }

    private static void fail(AssistantStream stream, String name, ProviderException e) {
        if (stream.isCancelled()) {
            stream.fail(e);
        } else {
            stream.error(StopReason.ERROR, Objects.requireNonNullElse(e.getMessage(), name + " request failed"));
        }
    }
}
