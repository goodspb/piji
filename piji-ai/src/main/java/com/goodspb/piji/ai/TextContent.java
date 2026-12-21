package com.goodspb.piji.ai;

import org.jspecify.annotations.Nullable;

/**
 * Plain text.
 *
 * @param text the text
 * @param signature provider-specific opaque data about an assistant's text that must be sent back
 *     unchanged to the same model (for OpenAI Responses, the output message id and phase); {@code null}
 *     for user text and for providers that have none
 */
public record TextContent(String text, @Nullable String signature) implements UserContent, AssistantContent {

    /**
     * Creates text without a signature.
     *
     * @param text the text
     */
    public TextContent(String text) {
        this(text, null);
    }
}
