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
import com.goodspb.piji.ai.internal.OpenAiEvents;
import com.goodspb.piji.ai.internal.OpenAiRequest;
import com.goodspb.piji.ai.internal.ProviderException;
import com.goodspb.piji.ai.internal.SseRunner;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * The OpenAI Chat Completions API ({@code POST <baseUrl>/chat/completions} with streaming), for OpenAI and
 * the many compatible endpoints: DeepSeek, Qwen (DashScope), Moonshot, OpenRouter, and local servers such as
 * llama.cpp, vLLM or Ollama. Differences between them are detected from the model's provider id and base URL.
 *
 * <p>The API key comes from {@link StreamOptions#apiKey()}, else the environment variable named after the
 * model's provider, such as {@code OPENAI_API_KEY} for {@code openai} or {@code DEEPSEEK_API_KEY} for
 * {@code deepseek}. Servers on the local machine may be used without a key. Each request runs on its own
 * virtual thread.
 */
public final class OpenAiCompletionsProvider implements ApiProvider {

    private static final AtomicInteger THREADS = new AtomicInteger();
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    /** The client to use; {@code null} for the shared one, which is created on first use. */
    private final @Nullable HttpClient client;
    private final UnaryOperator<@Nullable String> env;

    /** Creates a provider using a shared HTTP client and the process environment. */
    public OpenAiCompletionsProvider() {
        this.client = null;
        this.env = System::getenv;
    }

    /**
     * Creates a provider.
     *
     * @param client the HTTP client to send requests with
     * @param env looks up environment variables; returns {@code null} for unset ones
     */
    public OpenAiCompletionsProvider(HttpClient client, UnaryOperator<@Nullable String> env) {
        this.client = Objects.requireNonNull(client, "client");
        this.env = Objects.requireNonNull(env, "env");
    }

    @Override
    public Api api() {
        return Api.OPENAI_COMPLETIONS;
    }

    @Override
    public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
        var stream = new AssistantStream(model, options.cancel());
        Thread.ofVirtual()
                .name("piji-openai-" + THREADS.incrementAndGet())
                .start(() -> SseRunner.run(
                        stream,
                        client == null ? Http.sharedClient() : client,
                        () -> request(model, context, options),
                        "OpenAI-compatible",
                        options.retry(),
                        out -> new OpenAiEvents(out, model)));
        return stream;
    }

    private HttpRequest request(Model model, Context context, StreamOptions options) {
        URI uri = completionsUri(model.baseUrl());
        String apiKey = ApiKeys.find(options.apiKey(), model.provider(), env);
        if (apiKey == null && !isLocal(uri)) {
            throw new ProviderException(ApiKeys.missing(model.provider(), model.provider()));
        }
        var body = OpenAiRequest.build(model, context, options);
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
    static URI completionsUri(String baseUrl) {
        String base = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return URI.create(base + "/chat/completions");
    }

    static boolean isLocal(URI uri) {
        String host = uri.getHost();
        return host != null && LOCAL_HOSTS.contains(host);
    }
}
