package com.goodspb.piji.ai.provider;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.internal.AnthropicRequest;
import com.goodspb.piji.ai.internal.AnthropicRunner;
import com.goodspb.piji.ai.internal.ApiKeys;
import com.goodspb.piji.ai.internal.Http;
import com.goodspb.piji.ai.internal.ProviderException;
import java.net.http.HttpClient;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * The Anthropic Messages API ({@code POST /v1/messages} with streaming), for Anthropic and compatible
 * endpoints, through the official Anthropic SDK.
 *
 * <p>The API key comes from {@link StreamOptions#apiKey()}, else the environment variable named after the
 * model's provider: {@code ANTHROPIC_API_KEY} for {@code anthropic}. Each request runs on its own virtual
 * thread.
 */
public final class AnthropicProvider implements ApiProvider {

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
        AnthropicRunner.run(
                stream,
                client == null ? Http.sharedClient() : client,
                model,
                options.retry(),
                () -> AnthropicRequest.build(model, context, options, apiKey(model, options)));
    }

    private String apiKey(Model model, StreamOptions options) {
        String key = ApiKeys.find(options.apiKey(), model.provider(), env);
        if (key == null) {
            throw new ProviderException(ApiKeys.missing("Anthropic", model.provider()));
        }
        return key;
    }
}
