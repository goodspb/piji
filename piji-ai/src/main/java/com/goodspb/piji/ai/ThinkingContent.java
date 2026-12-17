package com.goodspb.piji.ai;

import org.jspecify.annotations.Nullable;

/**
 * Reasoning produced by the model before its answer.
 *
 * @param thinking the reasoning text; empty when {@code redacted}
 * @param signature provider-specific opaque data that must be sent back unchanged for multi-turn
 *     continuity (Anthropic's thinking signature, or the encrypted payload of redacted thinking)
 * @param redacted whether the provider redacted the reasoning; the payload is then in {@code signature}
 */
public record ThinkingContent(String thinking, @Nullable String signature, boolean redacted)
        implements AssistantContent {

    /**
     * Creates unredacted thinking.
     *
     * @param thinking the reasoning text
     * @param signature the provider signature, if any
     * @return the thinking block
     */
    public static ThinkingContent of(String thinking, @Nullable String signature) {
        return new ThinkingContent(thinking, signature, false);
    }
}
