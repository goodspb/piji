package com.goodspb.piji.ai.schema;

import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * The result of {@link SchemaValidator#parse(JsonNode, JsonNode)}.
 *
 * @param value the coerced value; a new node, so changing it does not change the input
 * @param errors how the coerced value fails the schema; empty when it is valid
 */
public record Validation(JsonNode value, List<ValidationError> errors) {

    /**
     * Copies the error list.
     *
     * @param value the coerced value
     * @param errors the errors
     */
    public Validation {
        errors = List.copyOf(errors);
    }

    /**
     * Returns whether the value is valid.
     *
     * @return {@code true} if there are no errors
     */
    public boolean ok() {
        return errors.isEmpty();
    }
}
