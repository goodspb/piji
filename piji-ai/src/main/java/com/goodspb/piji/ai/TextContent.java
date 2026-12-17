package com.goodspb.piji.ai;

/**
 * Plain text.
 *
 * @param text the text
 */
public record TextContent(String text) implements UserContent, AssistantContent {}
