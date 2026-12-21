package com.goodspb.piji.ai.provider;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.internal.ApiKeys;
import com.goodspb.piji.ai.internal.GoogleEvents;
import com.goodspb.piji.ai.internal.GoogleRequest;
import com.goodspb.piji.ai.internal.Http;
import com.goodspb.piji.ai.internal.Json;
import com.goodspb.piji.ai.internal.ProviderException;
import com.goodspb.piji.ai.internal.SseRunner;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * The Gemini API ({@code POST <baseUrl>/models/<id>:streamGenerateContent?alt=sse}). Gemini thinks in
 * summarized thoughts and returns thought signatures that must come back with the next request; they are kept
 * on the text, thinking and tool call blocks they arrive on.
 *
 * <p>The API key comes from {@link StreamOptions#apiKey()}, else {@code GEMINI_API_KEY} for the
 * {@code google} provider, or the variable named after any other provider using this API. It is sent in the
 * {@code x-goog-api-key} header. Each request runs on its own virtual thread.
 */
public final class GoogleProvider implements ApiProvider {

    private static final AtomicInteger THREADS = new AtomicInteger();

    /** The client to use; {@code null} for the shared one, which is created on first use. */
    private final @Nullable HttpClient client;
    private final UnaryOperator<@Nullable String> env;

    /** Creates a provider using a shared HTTP client and the process environment. */
    public GoogleProvider() {
        this.client = null;
        this.env = System::getenv;
    }

    /**
     * Creates a provider.
     *
     * @param client the HTTP client to send requests with
     * @param env looks up environment variables; returns {@code null} for unset ones
     */
    public GoogleProvider(HttpClient client, UnaryOperator<@Nullable String> env) {
        this.client = Objects.requireNonNull(client, "client");
        this.env = Objects.requireNonNull(env, "env");
    }

    @Override
    public Api api() {
        return Api.GOOGLE_GENERATIVE_AI;
    }

    @Override
    public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
        var stream = new AssistantStream(model, options.cancel());
        Thread.ofVirtual()
                .name("piji-google-" + THREADS.incrementAndGet())
                .start(() -> SseRunner.run(
                        stream,
                        client == null ? Http.sharedClient() : client,
                        () -> request(model, context, options),
                        "Google",
                        options.retry(),
                        out -> new GoogleEvents(out, model)));
        return stream;
    }

    private HttpRequest request(Model model, Context context, StreamOptions options) {
        String apiKey = ApiKeys.find(options.apiKey(), model.provider(), env);
        if (apiKey == null) {
            throw new ProviderException(ApiKeys.missing("Google", model.provider()));
        }
        var body = GoogleRequest.build(model, context, options);
        var builder = HttpRequest.newBuilder(streamUri(model.baseUrl(), model.id()))
                .header("content-type", "application/json")
                .header("accept", "text/event-stream")
                .header("x-goog-api-key", apiKey);
        for (Map<String, String> headers : List.of(model.headers(), options.headers())) {
            headers.forEach(builder::setHeader);
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body))).build();
    }

    /** The base URL includes the version path, as in {@code https://generativelanguage.googleapis.com/v1beta}. */
    static URI streamUri(String baseUrl, String modelId) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String id = URLEncoder.encode(modelId, StandardCharsets.UTF_8).replace("+", "%20");
        return URI.create(base + "/models/" + id + ":streamGenerateContent?alt=sse");
    }
}
