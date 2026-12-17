package com.goodspb.piji.ai.internal;

import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The shared JSON mapper and helpers for parsing model output.
 */
public final class Json {

    /** The shared, immutable mapper. */
    public static final JsonMapper MAPPER = JsonMapper.builder().build();

    private Json() {}

    /**
     * Parses the complete arguments text of a tool call. Empty text means no arguments.
     *
     * @param text the raw JSON text the model sent
     * @return the arguments, or an error describing why the text is not a JSON object
     */
    public static ParsedArguments parseArguments(String text) {
        if (text.isBlank()) {
            return new ParsedArguments(MAPPER.createObjectNode(), null);
        }
        try {
            JsonNode node = MAPPER.readTree(text);
            if (node instanceof ObjectNode object) {
                return new ParsedArguments(object, null);
            }
            return invalid("expected a JSON object but got " + node.getNodeType(), text);
        } catch (JacksonException e) {
            return invalid(e.getOriginalMessage(), text);
        }
    }

    private static ParsedArguments invalid(String reason, String text) {
        return new ParsedArguments(
                MAPPER.createObjectNode(), "Invalid tool call arguments (" + reason + "). Arguments text: " + text);
    }

    /**
     * The result of {@link #parseArguments(String)}.
     *
     * @param arguments the parsed arguments; empty when {@code error} is set
     * @param error why the text could not be used, including the text itself
     */
    public record ParsedArguments(ObjectNode arguments, @Nullable String error) {}
}
