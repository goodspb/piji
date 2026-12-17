package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.CancellationToken;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** Sends provider requests and turns error responses into {@link ProviderException}s. */
public final class Http {

    /** Error bodies longer than this are cut in messages. */
    static final int MAX_ERROR_BODY = 2000;

    private Http() {}

    /**
     * Returns the HTTP client shared by providers created without one. It is created on first use, so
     * registering providers starts no threads.
     *
     * @return the shared client
     */
    public static HttpClient sharedClient() {
        return SharedClient.INSTANCE;
    }

    /** Holds the shared client; loaded on first use. */
    private static final class SharedClient {
        static final HttpClient INSTANCE = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    }

    /**
     * Sends a request and waits for the response headers. Cancelling the token aborts the wait.
     *
     * @param client the HTTP client
     * @param request the request
     * @param cancel cancels the request
     * @param providerName the provider name used in error messages, such as {@code Anthropic}
     * @return the response, with a 2xx status; the caller must close its body
     * @throws ProviderException if the provider answered with an error status
     * @throws IOException if the request failed
     * @throws InterruptedException if the thread was interrupted
     * @throws CancellationException if the token was cancelled
     */
    public static HttpResponse<InputStream> send(
            HttpClient client, HttpRequest request, CancellationToken cancel, String providerName)
            throws IOException, InterruptedException {
        var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        var registration = cancel.onCancel(() -> future.cancel(true));
        HttpResponse<InputStream> response;
        try {
            response = future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IOException(cause);
        } finally {
            registration.close();
        }
        int status = response.statusCode();
        if (status / 100 != 2) {
            String body;
            try (InputStream in = response.body()) {
                body = new String(in.readNBytes(MAX_ERROR_BODY * 4), StandardCharsets.UTF_8);
            }
            throw new ProviderException(
                    errorMessage(providerName, status, body), status, retryAfter(response));
        }
        return response;
    }

    /**
     * Builds the message for an error response. Anthropic and OpenAI-style bodies put the details in an
     * {@code error} object with {@code type} and {@code message}; other bodies are quoted, cut to a size.
     *
     * @param providerName the provider name
     * @param status the HTTP status
     * @param body the response body
     * @return the message
     */
    static String errorMessage(String providerName, int status, String body) {
        String prefix = providerName + " API error " + status;
        try {
            JsonNode error = Json.MAPPER.readTree(body).path("error");
            String message = error.path("message").asString("");
            if (!message.isBlank()) {
                String type = error.path("type").asString("");
                return type.isBlank() ? prefix + ": " + message : prefix + " (" + type + "): " + message;
            }
        } catch (JacksonException e) {
            // Not JSON: quote the body below.
        }
        String trimmed = body.strip();
        if (trimmed.isEmpty()) {
            return prefix;
        }
        if (trimmed.length() > MAX_ERROR_BODY) {
            trimmed = trimmed.substring(0, MAX_ERROR_BODY) + "...";
        }
        return prefix + ": " + trimmed;
    }

    /** Reads a {@code retry-after} header given in seconds; HTTP dates are ignored. */
    private static @Nullable Duration retryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("retry-after").flatMap(value -> {
            try {
                double seconds = Double.parseDouble(value.strip());
                return seconds >= 0 ? Optional.of(Duration.ofMillis((long) (seconds * 1000))) : Optional.<Duration>empty();
            } catch (NumberFormatException e) {
                return Optional.<Duration>empty();
            }
        }).orElse(null);
    }
}
