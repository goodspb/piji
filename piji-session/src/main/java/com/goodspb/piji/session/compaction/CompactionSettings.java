package com.goodspb.piji.session.compaction;

/**
 * When to compact and how much to keep, Pi's {@code CompactionSettings}.
 *
 * @param enabled whether automatic compaction runs
 * @param reserveTokens the room left free in the context window; compaction starts once the context grows past
 *     {@code contextWindow - reserveTokens}
 * @param keepRecentTokens about how many tokens of the newest messages are kept as they are
 */
public record CompactionSettings(boolean enabled, int reserveTokens, int keepRecentTokens) {

    /** Pi's defaults: enabled, 16384 tokens reserved, about 20000 kept. */
    public static final CompactionSettings DEFAULT = new CompactionSettings(true, 16_384, 20_000);

    /**
     * Rejects negative sizes.
     *
     * @param enabled whether automatic compaction runs
     * @param reserveTokens the room left free in the context window
     * @param keepRecentTokens about how many recent tokens are kept
     */
    public CompactionSettings {
        if (reserveTokens < 0 || keepRecentTokens < 0) {
            throw new IllegalArgumentException("Compaction token counts must not be negative");
        }
    }

    /**
     * Whether a context of this size should be compacted.
     *
     * @param contextTokens the context size
     * @param contextWindow the model's context window
     * @return whether compaction is enabled and the context has grown past the reserve
     */
    public boolean shouldCompact(long contextTokens, long contextWindow) {
        return enabled && contextTokens > contextWindow - reserveTokens;
    }
}
