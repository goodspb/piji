package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.RetryPolicy;
import com.openai.core.RequestOptions;
import com.openai.core.http.Headers;
import com.openai.core.http.HttpClient;
import com.openai.core.http.HttpRequest;
import com.openai.core.http.HttpRequestBody;
import com.openai.core.http.HttpResponse;
import com.openai.errors.OpenAIIoException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.util.concurrent.CompletableFuture;

/**
 * Sends the OpenAI SDK's requests through a JDK HTTP client, with piji's retries, cancellation and error
 * messages. One instance serves one request.
 *
 * <p>Error responses are thrown as {@link ProviderException} and never reach the SDK. Failures to send are
 * wrapped in {@link OpenAIIoException}, since the SDK's interface declares no checked exceptions.
 */
final class OpenAiTransport implements HttpClient {

    private final java.net.http.HttpClient client;
    private final CancellationToken cancel;
    private final RetryPolicy retry;
    private final String name;

    /**
     * Creates a transport.
     *
     * @param client the client to send with; it is not closed with this transport
     * @param cancel cancels the request and any wait before a retry
     * @param retry how failures before the response are retried
     * @param name the provider name used in error messages
     */
    OpenAiTransport(java.net.http.HttpClient client, CancellationToken cancel, RetryPolicy retry, String name) {
        this.client = client;
        this.cancel = cancel;
        this.retry = retry;
        this.name = name;
    }

    @Override
    public HttpResponse execute(HttpRequest request, RequestOptions options) {
        try {
            return new Response(Retry.send(client, convert(request), cancel, name, retry));
        } catch (IOException | InterruptedException e) {
            throw new OpenAIIoException("Request failed", e);
        }
    }

    @Override
    public CompletableFuture<HttpResponse> executeAsync(HttpRequest request, RequestOptions options) {
        throw new UnsupportedOperationException("piji uses the blocking client only");
    }

    @Override
    public void close() {
        // The JDK client is shared.
    }

    private static java.net.http.HttpRequest convert(HttpRequest request) {
        var builder = java.net.http.HttpRequest.newBuilder(URI.create(request.url()));
        Headers headers = request.headers();
        for (String name : headers.names()) {
            headers.values(name).forEach(value -> builder.header(name, value));
        }
        BodyPublisher publisher = BodyPublishers.noBody();
        HttpRequestBody requestBody = request.body();
        if (requestBody != null) {
            try (HttpRequestBody body = requestBody) {
                String contentType = body.contentType();
                if (contentType != null && !headers.names().contains("content-type")) {
                    builder.header("content-type", contentType);
                }
                var bytes = new ByteArrayOutputStream();
                body.writeTo(bytes);
                // Buffered, so that a retry can send it again.
                publisher = BodyPublishers.ofByteArray(bytes.toByteArray());
            }
        }
        return builder.method(request.method().name(), publisher).build();
    }

    /** A JDK response as the SDK sees it. */
    private record Response(java.net.http.HttpResponse<InputStream> response) implements HttpResponse {

        @Override
        public int statusCode() {
            return response.statusCode();
        }

        @Override
        public Headers headers() {
            var builder = Headers.builder();
            response.headers().map().forEach(builder::put);
            return builder.build();
        }

        @Override
        public InputStream body() {
            return response.body();
        }

        @Override
        public void close() {
            try {
                response.body().close();
            } catch (IOException e) {
                // The response is no longer needed; a failed close changes nothing.
            }
        }
    }
}
