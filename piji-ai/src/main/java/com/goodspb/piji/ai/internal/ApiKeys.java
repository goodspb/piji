package com.goodspb.piji.ai.internal;

import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/** Finds the API key of a request: the one passed in, else the provider's environment variable. */
public final class ApiKeys {

    /** Providers whose variable does not follow the naming rule, as in pi's {@code env-api-keys.ts}. */
    private static final Map<String, String> SPECIAL = Map.of("google", "GEMINI_API_KEY");

    private ApiKeys() {}

    /**
     * Returns the environment variable that holds a provider's key: the provider id in upper case, with
     * characters other than letters and digits replaced by {@code _}, followed by {@code _API_KEY}. For
     * example {@code anthropic} reads {@code ANTHROPIC_API_KEY}. The exception is {@code google}, which
     * reads {@code GEMINI_API_KEY}.
     *
     * @param provider the provider id
     * @return the variable name
     */
    public static String envVar(String provider) {
        String special = SPECIAL.get(provider);
        return special != null ? special : provider.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_") + "_API_KEY";
    }

    /**
     * Looks up a key.
     *
     * @param explicit the key passed with the request, if any
     * @param provider the provider id
     * @param env looks up environment variables
     * @return the key, or {@code null} if there is none
     */
    public static @Nullable String find(
            @Nullable String explicit, String provider, UnaryOperator<@Nullable String> env) {
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        String fromEnv = env.apply(envVar(provider));
        return fromEnv == null || fromEnv.isBlank() ? null : fromEnv;
    }

    /**
     * Returns the error message for a missing key.
     *
     * @param providerName the provider name shown to the user
     * @param provider the provider id
     * @return the message
     */
    public static String missing(String providerName, String provider) {
        return "No API key for " + providerName + ": set " + envVar(provider) + " or pass one in StreamOptions";
    }
}
