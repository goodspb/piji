package com.goodspb.piji.ai;

import java.time.Instant;

/**
 * One entry of a conversation transcript.
 *
 * <p>System prompts and tool declarations are part of the transcript too, carried by
 * {@link SystemMessage}s; see {@link Transcripts} for how they are replayed.
 */
public sealed interface Message permits SystemMessage, UserMessage, AssistantMessage, ToolResultMessage {

    /**
     * Returns when the message was created.
     *
     * @return the creation time
     */
    Instant timestamp();
}
