package com.goodspb.piji.ai;

/**
 * Content an assistant message may hold: text, thinking and tool calls.
 */
public sealed interface AssistantContent extends Content permits TextContent, ThinkingContent, ToolCall {}
