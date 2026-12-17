package com.goodspb.piji.ai;

/**
 * Content a user message or a tool result may hold: text and images.
 */
public sealed interface UserContent extends Content permits TextContent, ImageContent {}
