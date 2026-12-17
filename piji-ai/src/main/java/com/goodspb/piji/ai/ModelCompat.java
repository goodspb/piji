package com.goodspb.piji.ai;

import org.jspecify.annotations.Nullable;

/**
 * Per-model differences in what a wire protocol accepts. Providers read the flags that apply to their API
 * and ignore the rest.
 *
 * @param adaptiveThinking the model only accepts adaptive thinking with an effort level, not a fixed token
 *     budget (Anthropic: Claude Opus 4.6 and later, Sonnet 4.6 and later, Fable 5)
 * @param supportsTemperature the model accepts a sampling temperature
 * @param reasoningEffortOff the {@code reasoning_effort} that turns reasoning off, such as {@code "none"}
 *     for some OpenAI models; {@code null} sends no effort when thinking is off, which leaves the server's
 *     default (OpenAI-compatible APIs)
 */
public record ModelCompat(boolean adaptiveThinking, boolean supportsTemperature, @Nullable String reasoningEffortOff) {

    /** The behavior of most models: budget-based thinking, a settable temperature, no explicit "off" effort. */
    public static final ModelCompat DEFAULT = new ModelCompat(false, true, null);

    /**
     * Returns a copy with the given adaptive-thinking flag.
     *
     * @param adaptiveThinking whether only adaptive thinking is accepted
     * @return the new compat flags
     */
    public ModelCompat withAdaptiveThinking(boolean adaptiveThinking) {
        return new ModelCompat(adaptiveThinking, supportsTemperature, reasoningEffortOff);
    }

    /**
     * Returns a copy with the given temperature flag.
     *
     * @param supportsTemperature whether a temperature is accepted
     * @return the new compat flags
     */
    public ModelCompat withSupportsTemperature(boolean supportsTemperature) {
        return new ModelCompat(adaptiveThinking, supportsTemperature, reasoningEffortOff);
    }

    /**
     * Returns a copy with the given "off" reasoning effort.
     *
     * @param reasoningEffortOff the effort that turns reasoning off, or {@code null} to send none
     * @return the new compat flags
     */
    public ModelCompat withReasoningEffortOff(@Nullable String reasoningEffortOff) {
        return new ModelCompat(adaptiveThinking, supportsTemperature, reasoningEffortOff);
    }
}
