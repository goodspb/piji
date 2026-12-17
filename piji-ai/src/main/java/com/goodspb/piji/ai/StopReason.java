package com.goodspb.piji.ai;

/**
 * Why an assistant response ended.
 */
public enum StopReason {
    /** The model finished its answer. */
    STOP,
    /** The output token limit cut the response off; tool call arguments may be truncated. */
    LENGTH,
    /** The model stopped to wait for tool results. */
    TOOL_USE,
    /** The request failed; see {@link AssistantMessage#errorMessage()}. */
    ERROR,
    /** The request was cancelled; the message holds the content received before that. */
    ABORTED
}
