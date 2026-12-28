package com.goodspb.piji.evals;

import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * What happened during a run, as far as it got.
 *
 * @param stopReason how the last response ended, or {@code null} if there was none
 * @param errorMessage the last response's error, if it had one
 * @param finalText the text of the last response
 * @param turns how many responses the agent finished
 * @param toolCalls how many tool calls it ran
 * @param toolErrors how many of them gave the model an error
 * @param usage the tokens and cost of all responses and compactions
 * @param priced whether the model has prices; without them the cost in {@code usage} means nothing
 * @param elapsed how long the agent worked
 */
public record RunRecord(@Nullable StopReason stopReason, @Nullable String errorMessage, String finalText, int turns,
        int toolCalls, int toolErrors, Usage usage, boolean priced, Duration elapsed) {}
