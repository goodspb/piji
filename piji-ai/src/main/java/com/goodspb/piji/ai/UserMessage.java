package com.goodspb.piji.ai;

import java.time.Instant;
import java.util.List;

/**
 * A message from the user.
 *
 * @param content text and image blocks
 * @param timestamp when the message was created
 */
public record UserMessage(List<UserContent> content, Instant timestamp) implements Message {

    /**
     * Copies the content into an unmodifiable list.
     *
     * @param content text and image blocks
     * @param timestamp creation time
     */
    public UserMessage {
        content = List.copyOf(content);
    }

    /**
     * Creates a text-only user message.
     *
     * @param text the message text
     * @return the message, timestamped now
     */
    public static UserMessage of(String text) {
        return new UserMessage(List.of(new TextContent(text)), Instant.now());
    }
}
