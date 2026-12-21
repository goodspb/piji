package com.goodspb.piji.ai;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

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
 * @param supportedThinking the thinking levels the model accepts, or {@code null} for the default set; see
 *     {@link #thinkingLevels()}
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
        ModelCompat compat,
        @Nullable List<ThinkingLevel> supportedThinking) {

    /** The thinking levels of a reasoning model that does not list its own: {@code off} through {@code high}. */
    public static final List<ThinkingLevel> DEFAULT_THINKING_LEVELS = List.of(ThinkingLevel.OFF, ThinkingLevel.MINIMAL,
            ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH);

    /**
     * Copies the collections into unmodifiable ones and sorts the thinking levels, lowest first.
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
     * @param supportedThinking the accepted thinking levels, or {@code null} for the default set
     * @throws IllegalArgumentException if {@code supportedThinking} is empty
     */
    public Model {
        input = Set.copyOf(input);
        headers = Map.copyOf(headers);
        if (supportedThinking != null) {
            if (supportedThinking.isEmpty()) {
                throw new IllegalArgumentException("supportedThinking must not be empty; use null for the default");
            }
            supportedThinking = List.copyOf(EnumSet.copyOf(supportedThinking));
        }
    }

    /**
     * Creates a model with the default thinking levels.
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
            Map<String, String> headers,
            ModelCompat compat) {
        this(id, name, provider, api, baseUrl, reasoning, input, contextWindow, maxTokens, cost, headers, compat,
                null);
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
                ModelCompat.DEFAULT, null);
    }

    /**
     * Returns a copy with another base URL, for proxies and tests.
     *
     * @param baseUrl the new base URL
     * @return the new model
     */
    public Model withBaseUrl(String baseUrl) {
        return new Model(id, name, provider, api, baseUrl, reasoning, input, contextWindow, maxTokens, cost,
                headers, compat, supportedThinking);
    }

    /**
     * Returns a copy with other compat flags.
     *
     * @param compat the new compat flags
     * @return the new model
     */
    public Model withCompat(ModelCompat compat) {
        return new Model(id, name, provider, api, baseUrl, reasoning, input, contextWindow, maxTokens, cost,
                headers, compat, supportedThinking);
    }

    /**
     * Returns whether the model accepts image input.
     *
     * @return {@code true} if images are accepted
     */
    public boolean acceptsImages() {
        return input.contains(InputType.IMAGE);
    }

    /**
     * Returns the thinking levels this model can be set to, as Pi's {@code getSupportedThinkingLevels}: only
     * {@code off} without reasoning; else the model's own {@link #supportedThinking()}, as Pi's
     * {@code thinkingLevelMap} narrows them; else {@code off} through {@code high}. Without a list of its own a
     * model is not offered {@code xhigh} or {@code max}, and providers send them as {@code high}.
     *
     * @return the levels, lowest first
     */
    public List<ThinkingLevel> thinkingLevels() {
        if (!reasoning) {
            return List.of(ThinkingLevel.OFF);
        }
        return supportedThinking != null ? supportedThinking : DEFAULT_THINKING_LEVELS;
    }

    /**
     * Returns the nearest level this model supports, as Pi's {@code clampThinkingLevel}: the level itself if
     * supported, else the next higher supported level, else the next lower one.
     *
     * @param level the requested level
     * @return a level from {@link #thinkingLevels()}
     */
    public ThinkingLevel clampThinking(ThinkingLevel level) {
        List<ThinkingLevel> levels = thinkingLevels();
        if (levels.contains(level)) {
            return level;
        }
        ThinkingLevel[] all = ThinkingLevel.values();
        for (int i = level.ordinal() + 1; i < all.length; i++) {
            if (levels.contains(all[i])) {
                return all[i];
            }
        }
        for (int i = level.ordinal() - 1; i >= 0; i--) {
            if (levels.contains(all[i])) {
                return all[i];
            }
        }
        return levels.getFirst();
    }
}
