package com.goodspb.piji.agent;

import com.goodspb.piji.ai.Tool;
import tools.jackson.databind.JsonNode;

/**
 * A tool the agent can run when the model asks for it.
 */
public interface AgentTool {

    /**
     * Returns the name the model calls the tool by.
     *
     * @return the tool name, unique among the agent's tools
     */
    String name();

    /**
     * Returns the name shown to people, such as in a UI.
     *
     * @return the display name
     */
    String label();

    /**
     * Returns what the tool does, for the model.
     *
     * @return the description
     */
    String description();

    /**
     * Returns the JSON Schema of the arguments, usually built with {@link com.goodspb.piji.ai.schema.Schema}.
     *
     * @return the parameter schema
     */
    JsonNode parameters();

    /**
     * Repairs arguments before they are checked against {@link #parameters()}, for tools that accept shapes models
     * send although the schema does not allow them. Must not change {@code args}; the default returns them as they
     * are.
     *
     * @param args the arguments as the model sent them, of any JSON type
     * @return the arguments to check
     */
    default JsonNode prepareArguments(JsonNode args) {
        return args;
    }

    /**
     * Runs the tool. The arguments have already been checked and coerced against {@link #parameters()}.
     *
     * <p>Report a failure either by throwing or by returning a result with {@link ToolResult#isError()} set;
     * the model sees an error result either way and the run goes on. Returning keeps {@code details} for the
     * UI.
     *
     * @param toolCallId the id of the tool call being answered
     * @param args the validated arguments
     * @param ctx cancellation, progress updates and the working directory
     * @return the result
     * @throws Exception when the tool fails; the message becomes the error result
     */
    ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws Exception;

    /**
     * Returns the declaration sent to the model.
     *
     * @return the tool's name, description and parameters
     */
    default Tool definition() {
        return new Tool(name(), description(), parameters());
    }
}
