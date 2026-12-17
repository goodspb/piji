package com.goodspb.piji.ai;

/**
 * Token counts and cost of one response.
 *
 * <p>{@code input} counts only uncached input tokens; the whole prompt is
 * {@code input + cacheRead + cacheWrite}.
 *
 * @param input uncached input tokens
 * @param output output tokens, reasoning included
 * @param cacheRead input tokens read from the prompt cache
 * @param cacheWrite input tokens written to the prompt cache
 * @param totalTokens the sum of the four counts
 * @param cost the cost at the model's prices
 */
public record Usage(long input, long output, long cacheRead, long cacheWrite, long totalTokens, UsageCost cost) {

    /** No tokens, no cost. */
    public static final Usage EMPTY = new Usage(0, 0, 0, 0, 0, UsageCost.ZERO);

    /**
     * Creates usage from token counts, computing the total and the cost.
     *
     * @param input uncached input tokens
     * @param output output tokens
     * @param cacheRead input tokens read from the cache
     * @param cacheWrite input tokens written to the cache
     * @param prices the model's prices
     * @return the usage
     */
    public static Usage of(long input, long output, long cacheRead, long cacheWrite, ModelCost prices) {
        return new Usage(
                input,
                output,
                cacheRead,
                cacheWrite,
                input + output + cacheRead + cacheWrite,
                prices.costOf(input, output, cacheRead, cacheWrite));
    }

    /**
     * Adds another usage to this one, for session totals.
     *
     * @param other the usage to add
     * @return the sum
     */
    public Usage plus(Usage other) {
        return new Usage(
                input + other.input,
                output + other.output,
                cacheRead + other.cacheRead,
                cacheWrite + other.cacheWrite,
                totalTokens + other.totalTokens,
                cost.plus(other.cost));
    }
}
