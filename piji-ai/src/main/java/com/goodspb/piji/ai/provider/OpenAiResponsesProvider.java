package com.goodspb.piji.ai.provider;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.internal.ApiKeys;
import com.goodspb.piji.ai.internal.Http;
import com.goodspb.piji.ai.internal.Json;
import com.goodspb.piji.ai.internal.ProviderException;
import com.goodspb.piji.ai.internal.ResponsesEvents;
import com.goodspb.piji.ai.internal.ResponsesRequest;
import com.goodspb.piji.ai.internal.SseRunner;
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
 * The OpenAI Responses API ({@code POST <baseUrl>/responses} with streaming). Unlike Chat Completions, it lets
 * reasoning models think while they use tools, and it returns their reasoning encrypted so it can be sent back
 * on the next request. Requests are sent with {@code store: false}: OpenAI keeps nothing between requests.
 *
 * <p>The API key comes from {@link StreamOptions#apiKey()}, else the environment variable named after the
 * model's provider, such as {@code OPENAI_API_KEY} for {@code openai}. Servers on the local machine may be
 * used without a key. Each request runs on its own virtual thread.
 */
public final class OpenAiResponsesProvider implements ApiProvider {

    private static final AtomicInteger THREADS = new AtomicInteger();

    /** The client to use; {@code null} for the shared one, which is created on first use. */
    private final @Nullable HttpClient client;
    private final UnaryOperator<@Nullable String> env;

    /** Creates a provider using a shared HTTP client and the process environment. */
    public OpenAiResponsesProvider() {
        this.client = null;
        this.env = System::getenv;
    }

    /**
     * Creates a provider.
     *
     * @param client the HTTP client to send requests with
     * @param env looks up environment variables; returns {@code null} for unset ones
     */
    public OpenAiResponsesProvider(HttpClient client, UnaryOperator<@Nullable String> env) {
        this.client = Objects.requireNonNull(client, "client");
        this.env = Objects.requireNonNull(env, "env");
    }

    @Override
    public Api api() {
        return Api.OPENAI_RESPONSES;
    }

    @Override
    public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
        var stream = new AssistantStream(model, options.cancel());
        Thread.ofVirtual()
                .name("piji-openai-responses-" + THREADS.incrementAndGet())
                .start(() -> SseRunner.run(
                        stream,
                        client == null ? Http.sharedClient() : client,
                        () -> request(model, context, options),
                        "OpenAI Responses",
                        options.retry(),
                        out -> new ResponsesEvents(out, model)));
        return stream;
    }

    private HttpRequest request(Model model, Context context, StreamOptions options) {
        URI uri = responsesUri(model.baseUrl());
        String apiKey = ApiKeys.find(options.apiKey(), model.provider(), env);
        if (apiKey == null && !OpenAiCompletionsProvider.isLocal(uri)) {
            throw new ProviderException(ApiKeys.missing(model.provider(), model.provider()));
        }
        var body = ResponsesRequest.build(model, context, options);
        var builder = HttpRequest.newBuilder(uri)
                .header("content-type", "application/json")
                .header("accept", "text/event-stream");
        if (apiKey != null) {
            builder.header("authorization", "Bearer " + apiKey);
        }
        for (Map<String, String> headers : List.of(model.headers(), options.headers())) {
            headers.forEach(builder::setHeader);
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(body))).build();
    }

    /** The base URL includes the version path, as in {@code https://api.openai.com/v1}. */
    static URI responsesUri(String baseUrl) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return URI.create(base + "/responses");
    }
}
