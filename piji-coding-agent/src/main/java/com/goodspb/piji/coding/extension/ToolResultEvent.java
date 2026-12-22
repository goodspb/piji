package com.goodspb.piji.coding.extension;

import com.goodspb.piji.agent.ToolResult;
import tools.jackson.databind.JsonNode;

/**
 * A tool's result before the model sees it, Pi's {@code tool_result} event.
 *
 * @param toolCallId the call's id
 * @param toolName the tool
 * @param input the arguments; a copy, so changing it changes nothing
 * @param result the result so far
 */
public record ToolResultEvent(String toolCallId, String toolName, JsonNode input, ToolResult result) {}
