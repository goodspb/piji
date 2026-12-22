package com.goodspb.piji.coding.extension;

import tools.jackson.databind.JsonNode;

/**
 * A tool call about to run, Pi's {@code tool_call} event.
 *
 * @param toolCallId the call's id
 * @param toolName the tool
 * @param input the validated arguments; a copy, so changing it changes nothing
 */
public record ToolCallEvent(String toolCallId, String toolName, JsonNode input) {}
