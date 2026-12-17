package com.goodspb.piji.ai;

/**
 * A block of message content.
 *
 * <p>Which blocks a message may hold is expressed by the two sub-interfaces: {@link UserContent} for user
 * messages and tool results, {@link AssistantContent} for assistant messages. {@link TextContent} is both.
 */
public sealed interface Content permits UserContent, AssistantContent {}
