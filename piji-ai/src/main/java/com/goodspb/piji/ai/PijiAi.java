package com.goodspb.piji.ai;

import com.goodspb.piji.ai.provider.AnthropicProvider;
import com.goodspb.piji.ai.provider.FauxProvider;
import com.goodspb.piji.ai.provider.OpenAiCompletionsProvider;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * The entry point of the LLM API: routes each request to the {@link ApiProvider} of the model's
 * {@link Api}.
 *
 * <p>Instances are immutable and hold no global state, so tests and applications can each build their own
 * with different providers. {@link #defaults()} has the built-in providers.
 *
 * <pre>{@code
 * PijiAi ai = PijiAi.defaults();
 * AssistantMessage reply = ai.complete(model, Context.of("Be brief.", List.of(), List.of(UserMessage.of("Hi"))));
 * }</pre>
 */
public final class PijiAi {

    private static final PijiAi DEFAULTS = builder().builtIns().build();

    private final Map<Api, ApiProvider> providers;

    private PijiAi(Map<Api, ApiProvider> providers) {
        this.providers = providers.isEmpty() ? Map.of() : new EnumMap<>(providers);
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
        try {
            return provider.stream(model, context, options);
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

        private Builder() {}

        /**
         * Adds the built-in providers, replacing any registered for the same APIs.
         *
         * @return this builder
         */
        public Builder builtIns() {
            return provider(new FauxProvider())
                    .provider(new AnthropicProvider())
                    .provider(new OpenAiCompletionsProvider());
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
         * Builds the instance.
         *
         * @return the new instance
         */
        public PijiAi build() {
            return new PijiAi(providers);
        }
    }
}
