package com.goodspb.piji.ai;

import java.util.Map;
import java.util.Set;

/**
 * Description of a chat model and how to reach it.
 *
 * @param id the model id the provider expects, such as {@code claude-sonnet-4-5}
 * @param name a human-readable name
 * @param provider the provider id, such as {@code anthropic}
 * @param api the wire protocol
 * @param baseUrl the API base URL
 * @param reasoning whether the model supports thinking
 * @param input the accepted input kinds
 * @param contextWindow the maximum prompt plus output size, in tokens
 * @param maxTokens the maximum output size, in tokens
 * @param cost the prices
 * @param headers extra HTTP headers sent with every request
 * @param compat protocol quirks of this model
 */
public record Model(
        String id,
        String name,
        String provider,
        Api api,
        String baseUrl,
        boolean reasoning,
        Set<InputType> input,
        int contextWindow,
        int maxTokens,
        ModelCost cost,
        Map<String, String> headers,
        ModelCompat compat) {

    /**
     * Copies the collections into unmodifiable ones.
     *
     * @param id the model id
     * @param name a human-readable name
     * @param provider the provider id
     * @param api the wire protocol
     * @param baseUrl the API base URL
     * @param reasoning whether the model supports thinking
     * @param input the accepted input kinds
     * @param contextWindow the context window, in tokens
     * @param maxTokens the maximum output, in tokens
     * @param cost the prices
     * @param headers extra HTTP headers
     * @param compat protocol quirks
     */
    public Model {
        input = Set.copyOf(input);
        headers = Map.copyOf(headers);
    }

    /**
     * Creates a model with {@link ModelCompat#DEFAULT} compat flags.
     *
     * @param id the model id
     * @param name a human-readable name
     * @param provider the provider id
     * @param api the wire protocol
     * @param baseUrl the API base URL
     * @param reasoning whether the model supports thinking
     * @param input the accepted input kinds
     * @param contextWindow the context window, in tokens
     * @param maxTokens the maximum output, in tokens
     * @param cost the prices
     * @param headers extra HTTP headers
     */
    public Model(
            String id,
            String name,
            String provider,
            Api api,
            String baseUrl,
            boolean reasoning,
            Set<InputType> input,
            int contextWindow,
            int maxTokens,
            ModelCost cost,
            Map<String, String> headers) {
        this(id, name, provider, api, baseUrl, reasoning, input, contextWindow, maxTokens, cost, headers,
                ModelCompat.DEFAULT);
    }

    /**
     * Returns a copy with another base URL, for proxies and tests.
     *
     * @param baseUrl the new base URL
     * @return the new model
     */
    public Model withBaseUrl(String baseUrl) {
        return new Model(id, name, provider, api, baseUrl, reasoning, input, contextWindow, maxTokens, cost,
                headers, compat);
    }

    /**
     * Returns a copy with other compat flags.
     *
     * @param compat the new compat flags
     * @return the new model
     */
    public Model withCompat(ModelCompat compat) {
        return new Model(id, name, provider, api, baseUrl, reasoning, input, contextWindow, maxTokens, cost,
                headers, compat);
    }

    /**
     * Returns whether the model accepts image input.
     *
     * @return {@code true} if images are accepted
     */
    public boolean acceptsImages() {
        return input.contains(InputType.IMAGE);
    }
}
