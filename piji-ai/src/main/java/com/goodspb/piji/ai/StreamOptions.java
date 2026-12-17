package com.goodspb.piji.ai;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Per-request options.
 *
 * @param apiKey the API key; when absent it is looked up from the environment and then from the
 *     configured resolver
 * @param temperature the sampling temperature; provider default when absent
 * @param maxTokens the output token limit; the model's {@link Model#maxTokens()} when absent
 * @param thinking the requested reasoning level; ignored by models without reasoning
 * @param cancel cancels the request; the stream then ends with {@link StopReason#ABORTED}
 * @param headers extra HTTP headers, added to the model's own
 */
public record StreamOptions(
        @Nullable String apiKey,
        @Nullable Double temperature,
        @Nullable Integer maxTokens,
        ThinkingLevel thinking,
        CancellationToken cancel,
        Map<String, String> headers) {

    /**
     * Copies the headers into an unmodifiable map.
     *
     * @param apiKey the API key, if any
     * @param temperature the temperature, if any
     * @param maxTokens the output limit, if any
     * @param thinking the reasoning level
     * @param cancel the cancellation token
     * @param headers extra HTTP headers
     */
    public StreamOptions {
        headers = Map.copyOf(headers);
    }

    /**
     * Returns options with no overrides: no thinking, never cancelled.
     *
     * @return the default options
     */
    public static StreamOptions defaults() {
        return new StreamOptions(null, null, null, ThinkingLevel.OFF, CancellationToken.none(), Map.of());
    }

    /**
     * Returns a copy with the given API key.
     *
     * @param apiKey the API key
     * @return the new options
     */
    public StreamOptions withApiKey(@Nullable String apiKey) {
        return new StreamOptions(apiKey, temperature, maxTokens, thinking, cancel, headers);
    }

    /**
     * Returns a copy with the given reasoning level.
     *
     * @param thinking the reasoning level
     * @return the new options
     */
    public StreamOptions withThinking(ThinkingLevel thinking) {
        return new StreamOptions(apiKey, temperature, maxTokens, thinking, cancel, headers);
    }

    /**
     * Returns a copy with the given cancellation token.
     *
     * @param cancel the cancellation token
     * @return the new options
     */
    public StreamOptions withCancel(CancellationToken cancel) {
        return new StreamOptions(apiKey, temperature, maxTokens, thinking, cancel, headers);
    }

    /**
     * Returns a copy with the given output token limit.
     *
     * @param maxTokens the output limit, or {@code null} for the model's maximum
     * @return the new options
     */
    public StreamOptions withMaxTokens(@Nullable Integer maxTokens) {
        return new StreamOptions(apiKey, temperature, maxTokens, thinking, cancel, headers);
    }

    /**
     * Returns a copy with the given temperature.
     *
     * @param temperature the temperature, or {@code null} for the provider default
     * @return the new options
     */
    public StreamOptions withTemperature(@Nullable Double temperature) {
        return new StreamOptions(apiKey, temperature, maxTokens, thinking, cancel, headers);
    }
}
