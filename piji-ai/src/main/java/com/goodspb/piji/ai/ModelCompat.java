package com.goodspb.piji.ai;

/**
 * Per-model differences in what a wire protocol accepts. Providers read the flags that apply to their API
 * and ignore the rest.
 *
 * @param adaptiveThinking the model only accepts adaptive thinking with an effort level, not a fixed token
 *     budget (Anthropic: Claude Opus 4.6 and later, Sonnet 4.6 and later, Fable 5)
 * @param supportsTemperature the model accepts a sampling temperature
 */
public record ModelCompat(boolean adaptiveThinking, boolean supportsTemperature) {

    /** The behavior of most models: budget-based thinking and a settable temperature. */
    public static final ModelCompat DEFAULT = new ModelCompat(false, true);

    /**
     * Returns a copy with the given adaptive-thinking flag.
     *
     * @param adaptiveThinking whether only adaptive thinking is accepted
     * @return the new compat flags
     */
    public ModelCompat withAdaptiveThinking(boolean adaptiveThinking) {
        return new ModelCompat(adaptiveThinking, supportsTemperature);
    }

    /**
     * Returns a copy with the given temperature flag.
     *
     * @param supportsTemperature whether a temperature is accepted
     * @return the new compat flags
     */
    public ModelCompat withSupportsTemperature(boolean supportsTemperature) {
        return new ModelCompat(adaptiveThinking, supportsTemperature);
    }
}
