package com.goodspb.piji.ai.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.RetryPolicy;
import com.goodspb.piji.ai.StopReason;
import com.google.genai.Client;
import com.google.genai.ResponseStream;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import okhttp3.ConnectionSpec;
import okhttp3.OkHttpClient;

/** Runs a streaming request through the Google SDK and feeds its events to a stream. */
public final class GoogleRunner {

    /** The provider name in error messages. */
    static final String NAME = "Google";

    private GoogleRunner() {}

    /**
     * A request to send.
     *
     * @param apiKey the API key
     * @param headers headers that replace the SDK's
     * @param content what to send
     */
    public record Request(String apiKey, Map<String, String> headers, GoogleRequest.Body content) {}

    /**
     * Runs the request on the calling thread; call it from the provider's own thread. Never throws.
     *
     * @param stream the stream to feed and end
     * @param client the HTTP client
     * @param model the requested model
     * @param retry how failures before the response are retried
     * @param request builds the request; a {@link ProviderException} it throws ends the stream with that error
     */
    public static void run(
            AssistantStream stream, HttpClient client, Model model, RetryPolicy retry, Supplier<Request> request) {
        try {
            exchange(stream, client, model, retry, request.get());
        } catch (ProviderException e) {
            SdkStreams.fail(stream, NAME, e);
        } catch (ApiException e) {
            // Only errors sent inside the stream; the transport reports error responses itself.
            SdkStreams.fail(stream, NAME, new ProviderException(streamError(e)));
        } catch (GenAiIOException e) {
            Throwable cause = Objects.requireNonNullElse(e.getCause(), e);
            if (cause instanceof InterruptedIOException) {
                stream.error(StopReason.ABORTED, "Request was aborted");
            } else if (cause instanceof JsonProcessingException json) {
                SdkStreams.fail(stream, NAME,
                        new ProviderException("Could not read the Google response: " + json.getOriginalMessage()));
            } else {
                stream.fail(cause);
            }
        } catch (Throwable e) {
            // Errors too: the SDK throws them when a dependency or, in a native image, reflection metadata is
            // missing, and a stream that nobody ends blocks its reader forever.
            stream.fail(e);
        } finally {
            // A cancel that interrupted this thread after the last read must not leak further.
            Thread.interrupted();
        }
    }

    private static void exchange(
            AssistantStream stream, HttpClient client, Model model, RetryPolicy retry, Request request)
            throws IOException {
        var transport = new GoogleTransport(client, stream.cancellation(), retry, request.headers());
        try (Client sdk = sdk(transport, model.baseUrl(), request.apiKey());
                ResponseStream<GenerateContentResponse> response = sdk.models.generateContentStream(
                        model.id(), request.content().contents(), request.content().config())) {
            SdkStreams.read(stream, () -> {
                var events = new GoogleEvents(stream, model);
                var iterator = response.iterator();
                while (!stream.isCancelled() && iterator.hasNext()) {
                    events.accept(iterator.next());
                }
                return events::finish;
            });
        }
    }

    /**
     * Creates an SDK client for one request.
     *
     * @param transport sends the requests
     * @param baseUrl the base URL with the version path, such as {@code https://host/v1beta}
     * @param apiKey the API key
     * @return the client
     */
    static Client sdk(GoogleTransport transport, String baseUrl, String apiKey) {
        var http = new OkHttpClient.Builder()
                .addInterceptor(transport)
                // OkHttp never connects, so this only saves it from loading the system's certificates.
                .connectionSpecs(List.of(ConnectionSpec.CLEARTEXT))
                .build();
        return Client.builder()
                .apiKey(apiKey)
                // Set here so that the SDK's environment variables cannot switch piji to another service.
                .vertexAI(false)
                .httpOptions(HttpOptions.builder().baseUrl(baseUrl).apiVersion("").build())
                .clientOptions(ClientOptions.builder().customHttpClient(http).build())
                .build();
    }

    private static String streamError(ApiException e) {
        // The SDK's placeholder for an error without a status.
        String status = e.status().equals("UNKNOWN") ? "" : " " + e.status();
        return "Google API error " + e.code() + status + ": "
                + (e.message().isEmpty() ? "Unknown error" : e.message());
    }
}
