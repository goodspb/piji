package com.goodspb.piji.ai;

import java.util.Optional;

/**
 * A wire protocol for talking to models. Many providers share one API, such as every
 * OpenAI-compatible endpoint using {@link #OPENAI_COMPLETIONS}.
 */
public enum Api {
    /** Anthropic Messages API. */
    ANTHROPIC_MESSAGES("anthropic-messages"),
    /** OpenAI Chat Completions and compatible endpoints. */
    OPENAI_COMPLETIONS("openai-completions"),
    /** OpenAI Responses API. */
    OPENAI_RESPONSES("openai-responses"),
    /** Google Generative AI (Gemini) API. */
    GOOGLE_GENERATIVE_AI("google-generative-ai"),
    /** Scripted in-process provider for tests. */
    FAUX("faux");

    private final String id;

    Api(String id) {
        this.id = id;
    }

    /**
     * Returns the identifier used in configuration files, such as {@code anthropic-messages}.
     *
     * @return the identifier
     */
    public String id() {
        return id;
    }

    /**
     * Looks up an API by its identifier.
     *
     * @param id the identifier, such as {@code openai-completions}
     * @return the API, or empty if none has that identifier
     */
    public static Optional<Api> fromId(String id) {
        for (Api api : values()) {
            if (api.id.equals(id)) {
                return Optional.of(api);
            }
        }
        return Optional.empty();
    }
}
