package com.goodspb.piji.ai;

/**
 * Prices of a model, in US dollars per million tokens.
 *
 * @param input price of uncached input tokens
 * @param output price of output tokens, reasoning included
 * @param cacheRead price of input tokens read from the prompt cache
 * @param cacheWrite price of input tokens written to the prompt cache
 */
public record ModelCost(double input, double output, double cacheRead, double cacheWrite) {

    /** No charge, for local and test models. */
    public static final ModelCost FREE = new ModelCost(0, 0, 0, 0);

    private static final double PER_MILLION = 1_000_000.0;

    /**
     * Computes what the given token counts cost at these prices.
     *
     * @param inputTokens uncached input tokens
     * @param outputTokens output tokens
     * @param cacheReadTokens input tokens read from the cache
     * @param cacheWriteTokens input tokens written to the cache
     * @return the cost breakdown
     */
    public UsageCost costOf(long inputTokens, long outputTokens, long cacheReadTokens, long cacheWriteTokens) {
        return UsageCost.of(
                input * inputTokens / PER_MILLION,
                output * outputTokens / PER_MILLION,
                cacheRead * cacheReadTokens / PER_MILLION,
                cacheWrite * cacheWriteTokens / PER_MILLION);
    }
}
