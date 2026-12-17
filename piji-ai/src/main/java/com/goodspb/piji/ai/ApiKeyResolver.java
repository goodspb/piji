package com.goodspb.piji.ai;

import org.jspecify.annotations.Nullable;

/**
 * Supplies API keys that are neither passed with a request nor set in the environment, such as keys from a
 * user's configuration or short-lived tokens. Called before every request without a key, so a resolver can
 * hand out a fresh token each time.
 */
@FunctionalInterface
public interface ApiKeyResolver {

    /**
     * Returns the key for a provider.
     *
     * @param provider the provider id, such as {@code anthropic}
     * @return the key, or {@code null} if this resolver has none
     */
    @Nullable String apiKey(String provider);
}
