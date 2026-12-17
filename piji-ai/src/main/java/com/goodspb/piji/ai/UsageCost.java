package com.goodspb.piji.ai;

/**
 * The cost of one response, in US dollars, computed from {@link ModelCost} prices.
 *
 * @param input cost of uncached input tokens
 * @param output cost of output tokens
 * @param cacheRead cost of cache reads
 * @param cacheWrite cost of cache writes
 * @param total the sum of the four parts
 */
public record UsageCost(double input, double output, double cacheRead, double cacheWrite, double total) {

    /** Zero cost. */
    public static final UsageCost ZERO = new UsageCost(0, 0, 0, 0, 0);

    /**
     * Creates a cost whose total is the sum of the parts.
     *
     * @param input cost of uncached input tokens
     * @param output cost of output tokens
     * @param cacheRead cost of cache reads
     * @param cacheWrite cost of cache writes
     * @return the cost
     */
    public static UsageCost of(double input, double output, double cacheRead, double cacheWrite) {
        return new UsageCost(input, output, cacheRead, cacheWrite, input + output + cacheRead + cacheWrite);
    }

    /**
     * Adds another cost to this one.
     *
     * @param other the cost to add
     * @return the sum
     */
    public UsageCost plus(UsageCost other) {
        return of(input + other.input, output + other.output, cacheRead + other.cacheRead, cacheWrite + other.cacheWrite);
    }
}
