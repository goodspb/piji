package com.goodspb.piji.ai;

import tools.jackson.databind.JsonNode;

/**
 * A tool declaration the model may call.
 *
 * <p>The parameters node is shared, not copied: treat it as read-only.
 *
 * @param name the tool name
 * @param description what the tool does and when to use it, written for the model
 * @param parameters the JSON Schema of the arguments object
 */
public record Tool(String name, String description, JsonNode parameters) {}
