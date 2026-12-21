package com.goodspb.piji.ai;

import com.goodspb.piji.ai.internal.ApiKeys;
import com.goodspb.piji.ai.internal.EnvProxySelector;
import com.goodspb.piji.ai.internal.Http;
import com.goodspb.piji.ai.provider.AnthropicProvider;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.ai.provider.GoogleProvider;
import com.goodspb.piji.ai.provider.OpenAiCompletionsProvider;
import com.goodspb.piji.ai.provider.OpenAiResponsesProvider;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * The entry point of the LLM API: routes each request to the {@link ApiProvider} of the model's
 * {@link Api}.
 *
 * <p>Instances are immutable and hold no global state, so tests and applications can each build their own
 * with different providers. {@link #defaults()} has the built-in providers.
 *
 * <p>A request without an API key gets one from the environment variable named after the model's provider
 * ({@code ANTHROPIC_API_KEY}, {@code OPENAI_API_KEY}, {@code DEEPSEEK_API_KEY}, {@code DASHSCOPE_API_KEY},
 * {@code MOONSHOT_API_KEY}, {@code OPENROUTER_API_KEY}, ...), else from the {@link ApiKeyResolver} given to
 * the builder.
 *
 * <pre>{@code
 * PijiAi ai = PijiAi.defaults();
 * AssistantMessage reply = ai.complete(model, Context.of("Be brief.", List.of(), List.of(UserMessage.of("Hi"))));
 * }</pre>
 */
public final class PijiAi {

    private static final PijiAi DEFAULTS = builder().builtIns().build();

    private final Map<Api, ApiProvider> providers;
    private final @Nullable ApiKeyResolver apiKeys;
    private final UnaryOperator<@Nullable String> env;

    private PijiAi(Builder builder) {
        this.providers = builder.providers.isEmpty() ? Map.of() : new EnumMap<>(builder.providers);
        this.apiKeys = builder.apiKeys;
        this.env = builder.env;
    }

    /**
     * Returns the shared instance with the built-in providers.
     *
     * @return the default instance
     */
    public static PijiAi defaults() {
        return DEFAULTS;
    }

    /**
     * Creates an HTTP client configured like the one providers share by default: a 30 second connect timeout
     * and the proxy named by {@code HTTPS_PROXY}, {@code HTTP_PROXY} and {@code NO_PROXY} (lowercase names
     * first), read through {@code env}. Without proxy variables the JVM's default selector is used.
     *
     * @param env looks up a variable; returns {@code null} for unset ones
     * @return the new client
     */
    public static HttpClient httpClient(UnaryOperator<@Nullable String> env) {
        @Nullable ProxySelector jvmDefault = ProxySelector.getDefault();
        ProxySelector fallback = jvmDefault == null ? HttpClient.Builder.NO_PROXY : jvmDefault;
        return Http.newClient(EnvProxySelector.fromEnv(env, fallback));
    }

    /**
     * Returns the environment variable the built-in providers read a provider's API key from: the provider id
     * in upper case with {@code _API_KEY} appended, such as {@code ANTHROPIC_API_KEY}, except
     * {@code GEMINI_API_KEY} for {@code google}.
     *
     * @param provider the provider id
     * @return the variable name
     */
    public static String apiKeyEnvVar(String provider) {
        return ApiKeys.envVar(provider);
    }

    /**
     * Starts an empty builder; call {@link Builder#builtIns()} to start from the built-in providers.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Starts a streamed request. Never throws for request failures, a missing provider included: those end
     * the stream with an {@link AssistantEvent.Error} event.
     *
     * @param model the model to call
     * @param context the transcript to send
     * @param options per-request options
     * @return the event stream; close it to cancel the request
     */
    public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
        ApiProvider provider = providers.get(model.api());
        if (provider == null) {
            return failed(model, options, "No provider registered for API " + model.api().id());
        }
        StreamOptions resolved;
        try {
            resolved = withApiKey(model, options);
        } catch (RuntimeException e) {
            return failed(model, options, "API key resolver failed for " + model.provider() + ": " + e.getMessage());
        }
        try {
            return provider.stream(model, context, resolved);
        } catch (RuntimeException e) {
            // The provider broke its contract; keep ours.
            var stream = new AssistantStream(model, options.cancel());
            stream.fail(e);
            return stream;
        }
    }

    /**
     * Sends a request and waits for the final message.
     *
     * @param model the model to call
     * @param context the transcript to send
     * @param options per-request options
     * @return the final message; check its {@link AssistantMessage#stopReason()} for failures
     */
    public AssistantMessage complete(Model model, Context context, StreamOptions options) {
        try (var stream = stream(model, context, options)) {
            return stream.result();
        }
    }

    /**
     * Sends a request with {@link StreamOptions#defaults() default options} and waits for the final message.
     *
     * @param model the model to call
     * @param context the transcript to send
     * @return the final message
     */
    public AssistantMessage complete(Model model, Context context) {
        return complete(model, context, StreamOptions.defaults());
    }

    /**
     * Returns the provider registered for an API.
     *
     * @param api the API
     * @return the provider, or empty if none is registered
     */
    public Optional<ApiProvider> provider(Api api) {
        return Optional.ofNullable(providers.get(api));
    }

    /** Fills in a missing key: environment variable first, then the resolver. */
    private StreamOptions withApiKey(Model model, StreamOptions options) {
        String key = ApiKeys.find(options.apiKey(), model.provider(), env);
        if (key == null && apiKeys != null) {
            key = apiKeys.apiKey(model.provider());
        }
        return key == null || key.equals(options.apiKey()) ? options : options.withApiKey(key);
    }

    private static AssistantEventStream failed(Model model, StreamOptions options, String message) {
        var stream = new AssistantStream(model, options.cancel());
        stream.error(StopReason.ERROR, message);
        return stream;
    }

    /**
     * Builds a {@link PijiAi} with a chosen set of providers.
     */
    public static final class Builder {

        private final Map<Api, ApiProvider> providers = new EnumMap<>(Api.class);
        private @Nullable ApiKeyResolver apiKeys;
        private UnaryOperator<@Nullable String> env = System::getenv;

        private Builder() {}

        /**
         * Adds the built-in providers, replacing any registered for the same APIs.
         *
         * @return this builder
         */
        public Builder builtIns() {
            return provider(new FauxProvider())
                    .provider(new AnthropicProvider())
                    .provider(new OpenAiCompletionsProvider())
                    .provider(new OpenAiResponsesProvider())
                    .provider(new GoogleProvider());
        }

        /**
         * Adds the built-in providers sending requests through the given client, replacing any registered for the
         * same APIs. They read environment variables through the lookup set by {@link #environment}, so set that
         * first.
         *
         * @param client the HTTP client, such as one from {@link PijiAi#httpClient}
         * @return this builder
         */
        public Builder builtIns(HttpClient client) {
            Objects.requireNonNull(client, "client");
            return provider(new FauxProvider())
                    .provider(new AnthropicProvider(client, env))
                    .provider(new OpenAiCompletionsProvider(client, env))
                    .provider(new OpenAiResponsesProvider(client, env))
                    .provider(new GoogleProvider(client, env));
        }

        /**
         * Registers a provider for its API, replacing any provider registered for that API before.
         *
         * @param provider the provider
         * @return this builder
         */
        public Builder provider(ApiProvider provider) {
            providers.put(provider.api(), provider);
            return this;
        }

        /**
         * Sets the resolver asked for keys that are neither passed with a request nor in the environment.
         *
         * @param apiKeys the resolver
         * @return this builder
         */
        public Builder apiKeys(ApiKeyResolver apiKeys) {
            this.apiKeys = Objects.requireNonNull(apiKeys, "apiKeys");
            return this;
        }

        /**
         * Replaces the environment variable lookup, for tests and embedding; the default reads the process
         * environment.
         *
         * @param env looks up a variable; returns {@code null} for unset ones
         * @return this builder
         */
        public Builder environment(UnaryOperator<@Nullable String> env) {
            this.env = Objects.requireNonNull(env, "env");
            return this;
        }

        /**
         * Builds the instance.
         *
         * @return the new instance
         */
        public PijiAi build() {
            return new PijiAi(this);
        }
    }
}
