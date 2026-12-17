package com.goodspb.piji.ai.provider;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.internal.AnthropicEvents;
import com.goodspb.piji.ai.internal.AnthropicRequest;
import com.goodspb.piji.ai.internal.Http;
import com.goodspb.piji.ai.internal.Json;
import com.goodspb.piji.ai.internal.ProviderException;
import com.goodspb.piji.ai.internal.SseReader;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * The Anthropic Messages API ({@code POST /v1/messages} with streaming), for Anthropic and compatible
 * endpoints.
 *
 * <p>The API key comes from {@link StreamOptions#apiKey()}, else the {@code ANTHROPIC_API_KEY} environment
 * variable. Each request runs on its own virtual thread.
 */
public final class AnthropicProvider implements ApiProvider {

    /** The environment variable read when a request carries no API key. */
    public static final String API_KEY_ENV = "ANTHROPIC_API_KEY";

    private static final AtomicInteger THREADS = new AtomicInteger();

    /** The client to use; {@code null} for the shared one, which is created on first use. */
    private final @Nullable HttpClient client;
    private final UnaryOperator<@Nullable String> env;

    /** Creates a provider using a shared HTTP client and the process environment. */
    public AnthropicProvider() {
        this.client = null;
        this.env = System::getenv;
    }

    /**
     * Creates a provider.
     *
     * @param client the HTTP client to send requests with
     * @param env looks up environment variables; returns {@code null} for unset ones
     */
    public AnthropicProvider(HttpClient client, UnaryOperator<@Nullable String> env) {
        this.client = Objects.requireNonNull(client, "client");
        this.env = Objects.requireNonNull(env, "env");
    }

    @Override
    public Api api() {
        return Api.ANTHROPIC_MESSAGES;
    }

    @Override
    public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
        var stream = new AssistantStream(model, options.cancel());
        Thread.ofVirtual()
                .name("piji-anthropic-" + THREADS.incrementAndGet())
                .start(() -> run(stream, model, context, options));
        return stream;
    }

    private void run(AssistantStream stream, Model model, Context context, StreamOptions options) {
        try {
            String apiKey = apiKey(options);
            HttpRequest request = request(model, context, options, apiKey);
            CancellationToken cancel = stream.cancellation();
            var response = Http.send(client == null ? Http.sharedClient() : client, request, cancel, "Anthropic");
            Thread reader = Thread.currentThread();
            try (InputStream body = response.body();
                    var sse = new SseReader(body)) {
                // Closing the body and interrupting the reader both unblock a pending read.
                var registration = cancel.onCancel(() -> {
                    closeQuietly(body);
                    reader.interrupt();
                });
                try {
                    var events = new AnthropicEvents(stream, model);
                    SseReader.SseEvent event;
                    while ((event = sse.next()) != null) {
                        events.accept(event);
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
        } catch (ProviderException e) {
            if (stream.isCancelled()) {
                stream.fail(e);
            } else {
                stream.error(StopReason.ERROR, Objects.requireNonNullElse(e.getMessage(), "Anthropic request failed"));
            }
        } catch (InterruptedException e) {
            stream.error(StopReason.ABORTED, "Request was aborted");
        } catch (Exception e) {
            stream.fail(e);
        } finally {
            // A cancel that interrupted this thread after the last read must not leak into the pool.
            Thread.interrupted();
        }
    }

    private String apiKey(StreamOptions options) {
        String key = options.apiKey();
        if (key == null || key.isBlank()) {
            key = env.apply(API_KEY_ENV);
        }
        if (key == null || key.isBlank()) {
            throw new ProviderException("No API key for Anthropic: set " + API_KEY_ENV + " or pass one in StreamOptions");
        }
        return key;
    }

    private static HttpRequest request(Model model, Context context, StreamOptions options, String apiKey) {
        var body = AnthropicRequest.build(model, context, options);
        var builder = HttpRequest.newBuilder(messagesUri(model.baseUrl()))
                .header("content-type", "application/json")
                .header("accept", "text/event-stream")
                .header("anthropic-version", AnthropicRequest.API_VERSION)
                .header("x-api-key", apiKey);
        List<String> betas = AnthropicRequest.betas(body);
        if (!betas.isEmpty() && !AnthropicRequest.hasHeader("anthropic-beta", model.headers(), options.headers())) {
            builder.header("anthropic-beta", String.join(",", betas));
        }
        for (Map<String, String> headers : List.of(model.headers(), options.headers())) {
            headers.forEach(builder::setHeader);
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body))).build();
    }

    /** Accepts base URLs with or without a trailing slash or {@code /v1}. */
    static URI messagesUri(String baseUrl) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (base.endsWith("/v1")) {
            base = base.substring(0, base.length() - 3);
        }
        return URI.create(base + "/v1/messages");
    }

    private static void closeQuietly(InputStream body) {
        try {
            body.close();
        } catch (IOException e) {
            // The request is being cancelled; a failed close changes nothing.
        }
    }
}
