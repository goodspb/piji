package com.goodspb.piji.ai.schema;

import com.goodspb.piji.ai.internal.Json;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds JSON Schemas for tool parameters. Immutable: every method returns a new schema.
 *
 * <pre>{@code
 * JsonNode parameters = Schema.object()
 *         .prop("path", Schema.string().desc("File to read, relative to the working directory"))
 *         .prop("limit", Schema.integer().desc("Maximum number of lines"))
 *         .required("path")
 *         .build();
 * }</pre>
 */
public final class Schema {

    private final ObjectNode node;

    private Schema(ObjectNode node) {
        this.node = node;
    }

    private static Schema ofType(String type) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", type);
        return new Schema(node);
    }

    /**
     * Starts an object schema; add members with {@link #prop(String, Schema)}.
     *
     * @return the schema
     */
    public static Schema object() {
        Schema schema = ofType("object");
        schema.node.putObject("properties");
        return schema;
    }

    /**
     * Returns a string schema.
     *
     * @return the schema
     */
    public static Schema string() {
        return ofType("string");
    }

    /**
     * Returns a schema for whole numbers.
     *
     * @return the schema
     */
    public static Schema integer() {
        return ofType("integer");
    }

    /**
     * Returns a schema for any number.
     *
     * @return the schema
     */
    public static Schema number() {
        return ofType("number");
    }

    /**
     * Returns a boolean schema.
     *
     * @return the schema
     */
    public static Schema bool() {
        return ofType("boolean");
    }

    /**
     * Returns an array schema.
     *
     * @param items the schema of every item
     * @return the schema
     */
    public static Schema array(Schema items) {
        Schema schema = ofType("array");
        schema.node.set("items", items.node.deepCopy());
        return schema;
    }

    /**
     * Returns a string schema that allows only the given values.
     *
     * @param values the allowed values
     * @return the schema
     * @throws IllegalArgumentException if no value is given
     */
    public static Schema enumOf(String... values) {
        if (values.length == 0) {
            throw new IllegalArgumentException("An enum needs at least one value");
        }
        Schema schema = string();
        ArrayNode allowed = schema.node.putArray("enum");
        for (String value : values) {
            allowed.add(Objects.requireNonNull(value, "value"));
        }
        return schema;
    }

    /**
     * Returns a copy with a description, which the model reads to decide what to pass.
     *
     * @param description the description
     * @return the new schema
     */
    public Schema desc(String description) {
        ObjectNode copy = node.deepCopy();
        copy.put("description", description);
        return new Schema(copy);
    }

    /**
     * Returns a copy with a default value, which tells the model what an omitted value means. The validator
     * does not fill it in.
     *
     * @param value the default value
     * @return the new schema
     */
    public Schema defaultValue(JsonNode value) {
        ObjectNode copy = node.deepCopy();
        copy.set("default", value.deepCopy());
        return new Schema(copy);
    }

    /**
     * Returns a copy with a default string value.
     *
     * @param value the default value
     * @return the new schema
     */
    public Schema defaultValue(String value) {
        return defaultValue(Json.MAPPER.getNodeFactory().stringNode(value));
    }

    /**
     * Returns a copy with a default number value.
     *
     * @param value the default value
     * @return the new schema
     */
    public Schema defaultValue(long value) {
        return defaultValue(Json.MAPPER.getNodeFactory().numberNode(value));
    }

    /**
     * Returns a copy with a default boolean value.
     *
     * @param value the default value
     * @return the new schema
     */
    public Schema defaultValue(boolean value) {
        return defaultValue(Json.MAPPER.getNodeFactory().booleanNode(value));
    }

    /**
     * Returns a copy of this object schema with a member added or replaced.
     *
     * @param name the member name
     * @param schema the member schema
     * @return the new schema
     * @throws IllegalStateException if this is not an object schema
     */
    public Schema prop(String name, Schema schema) {
        requireObject("prop");
        ObjectNode copy = node.deepCopy();
        ((ObjectNode) copy.get("properties")).set(name, schema.node.deepCopy());
        return new Schema(copy);
    }

    /**
     * Returns a copy of this object schema with members marked as required.
     *
     * @param names the member names; each must have been added with {@link #prop(String, Schema)}
     * @return the new schema
     * @throws IllegalStateException if this is not an object schema
     * @throws IllegalArgumentException if a name is not a member
     */
    public Schema required(String... names) {
        requireObject("required");
        ObjectNode copy = node.deepCopy();
        ArrayNode required = copy.has("required") ? (ArrayNode) copy.get("required") : copy.putArray("required");
        for (String name : names) {
            if (!copy.get("properties").has(name)) {
                throw new IllegalArgumentException("Required property \"" + name + "\" is not a property");
            }
            boolean present = false;
            for (JsonNode existing : required) {
                present |= existing.asString().equals(name);
            }
            if (!present) {
                required.add(name);
            }
        }
        return new Schema(copy);
    }

    /**
     * Returns the schema as JSON.
     *
     * @return a new JSON node; changing it does not change this schema
     */
    public JsonNode build() {
        return node.deepCopy();
    }

    @Override
    public String toString() {
        return node.toString();
    }

    private void requireObject(String method) {
        if (!"object".equals(node.path("type").asString(""))) {
            throw new IllegalStateException(method + "() needs an object schema");
        }
    }
}
