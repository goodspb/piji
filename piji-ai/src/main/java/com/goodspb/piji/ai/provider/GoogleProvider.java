package com.goodspb.piji.ai.provider;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.internal.ApiKeys;
import com.goodspb.piji.ai.internal.GoogleRequest;
import com.goodspb.piji.ai.internal.GoogleRunner;
import com.goodspb.piji.ai.internal.Http;
import com.goodspb.piji.ai.internal.ProviderException;
import java.net.http.HttpClient;
import java.util.Objects;
import java.util.TreeMap;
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
                .start(() -> GoogleRunner.run(
                        stream,
                        client == null ? Http.sharedClient() : client,
                        model,
                        options.retry(),
                        () -> request(model, context, options)));
        return stream;
    }

    private GoogleRunner.Request request(Model model, Context context, StreamOptions options) {
        String apiKey = ApiKeys.find(options.apiKey(), model.provider(), env);
        if (apiKey == null) {
            throw new ProviderException(ApiKeys.missing("Google", model.provider()));
        }
        var headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(model.headers());
        headers.putAll(options.headers());
        return new GoogleRunner.Request(apiKey, headers, GoogleRequest.build(model, context, options));
    }
}
