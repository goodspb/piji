package com.goodspb.piji.ai.schema;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Checks values against JSON Schemas, using the keywords {@link Schema} builds: {@code type} (a name or a
 * list of names), {@code properties}, {@code required}, {@code items} and {@code enum}. Every other keyword,
 * such as those in schemas of MCP tools, is ignored, so a value is only ever rejected for what these keywords
 * say.
 *
 * <p>{@link #parse(JsonNode, JsonNode)} first coerces the value, as pi does for tool arguments, since models
 * often send a near miss: {@code "42"} for a number, {@code "true"} for a boolean, a number for a string, a
 * single value for an array, an enum value of the wrong type, or {@code null} for an optional property they
 * mean to leave out. Values that cannot be coerced are left as they are for the check to report.
 */
public final class SchemaValidator {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private SchemaValidator() {}

    /**
     * Checks a value without changing it.
     *
     * @param schema the schema
     * @param value the value
     * @return the errors; empty when the value is valid
     */
    public static List<ValidationError> validate(JsonNode schema, JsonNode value) {
        var errors = new ArrayList<ValidationError>();
        check(schema, value, "", errors);
        return errors;
    }

    /**
     * Coerces a value toward the schema, then checks it. The input is not changed.
     *
     * @param schema the schema
     * @param value the value, such as a tool call's arguments
     * @return the coerced value and its errors
     */
    public static Validation parse(JsonNode schema, JsonNode value) {
        JsonNode coerced = coerce(schema, value.deepCopy());
        return new Validation(coerced, validate(schema, coerced));
    }

    // ---- checking ------------------------------------------------------------------------------------

    private static void check(JsonNode schema, JsonNode value, String path, List<ValidationError> errors) {
        if (!schema.isObject()) {
            return;
        }
        List<String> types = types(schema);
        if (!types.isEmpty() && types.stream().noneMatch(type -> matches(value, type))) {
            errors.add(new ValidationError(path, "expected " + String.join(" or ", types) + ", got " + typeName(value)));
            return;
        }
        JsonNode allowed = schema.path("enum");
        if (allowed.isArray() && !contains(allowed, value)) {
            errors.add(new ValidationError(path, "expected one of " + listValues(allowed) + ", got " + value));
        }
        if (value instanceof ObjectNode object) {
            checkObject(schema, object, path, errors);
        } else if (value instanceof ArrayNode array && schema.path("items").isObject()) {
            for (int i = 0; i < array.size(); i++) {
                check(schema.get("items"), array.get(i), path + "/" + i, errors);
            }
        }
    }

    private static void checkObject(JsonNode schema, ObjectNode object, String path, List<ValidationError> errors) {
        // Errors follow the order of the schema's properties; required names without a schema come last.
        Set<String> missing = new LinkedHashSet<>();
        for (JsonNode name : schema.path("required")) {
            String key = name.asString("");
            if (!object.has(key)) {
                missing.add(key);
            }
        }
        for (var property : schema.path("properties").properties()) {
            String key = property.getKey();
            JsonNode member = object.get(key);
            if (member != null) {
                check(property.getValue(), member, path + "/" + escape(key), errors);
            } else if (missing.remove(key)) {
                errors.add(new ValidationError(path + "/" + escape(key), "required property is missing"));
            }
        }
        for (String key : missing) {
            errors.add(new ValidationError(path + "/" + escape(key), "required property is missing"));
        }
    }

    private static List<String> types(JsonNode schema) {
        JsonNode type = schema.path("type");
        if (type.isString()) {
            return List.of(type.asString());
        }
        var types = new ArrayList<String>();
        for (JsonNode item : type) {
            if (item.isString()) {
                types.add(item.asString());
            }
        }
        return types;
    }

    private static boolean matches(JsonNode value, String type) {
        return switch (type) {
            case "string" -> value.isString();
            case "number" -> value.isNumber();
            case "integer" -> isInteger(value);
            case "boolean" -> value.isBoolean();
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "null" -> value.isNull();
            // An unknown type name constrains nothing.
            default -> true;
        };
    }

    private static boolean isInteger(JsonNode value) {
        if (value.isIntegralNumber()) {
            return true;
        }
        if (!value.isNumber()) {
            return false;
        }
        BigDecimal decimal = value.decimalValue();
        return decimal.signum() == 0 || decimal.stripTrailingZeros().scale() <= 0;
    }

    private static String typeName(JsonNode value) {
        if (value.isNull()) {
            return "null";
        }
        if (isInteger(value)) {
            return "integer";
        }
        if (value.isNumber()) {
            return "number";
        }
        return value.isString() ? "string"
                : value.isBoolean() ? "boolean"
                : value.isArray() ? "array"
                : value.isObject() ? "object"
                : value.getNodeType().name().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean contains(JsonNode allowed, JsonNode value) {
        for (JsonNode member : allowed) {
            if (equal(member, value)) {
                return true;
            }
        }
        return false;
    }

    /** JSON equality: 1 and 1.0 are the same number. */
    private static boolean equal(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue()) == 0;
        }
        return a.equals(b);
    }

    private static String listValues(JsonNode allowed) {
        var values = new ArrayList<String>();
        allowed.forEach(member -> values.add(member.toString()));
        return String.join(", ", values);
    }

    /** JSON Pointer escaping of one path segment. */
    private static String escape(String key) {
        return key.replace("~", "~0").replace("/", "~1");
    }

    // ---- coercion ------------------------------------------------------------------------------------

    /** Returns the coerced value; objects and arrays are changed in place, so pass a copy. */
    private static JsonNode coerce(JsonNode schema, JsonNode value) {
        if (!schema.isObject()) {
            return value;
        }
        List<String> types = types(schema);
        JsonNode result = value;
        if (!types.isEmpty() && types.stream().noneMatch(type -> matches(value, type))) {
            for (String type : types) {
                JsonNode candidate = coercePrimitive(value, type, schema);
                if (candidate != value) {
                    result = candidate;
                    break;
                }
            }
        }
        JsonNode allowed = schema.path("enum");
        if (allowed.isArray() && !contains(allowed, result)) {
            result = coerceEnum(allowed, result);
        }
        if (result instanceof ObjectNode object) {
            coerceMembers(schema, object);
        } else if (result instanceof ArrayNode array && schema.path("items").isObject()) {
            for (int i = 0; i < array.size(); i++) {
                array.set(i, coerce(schema.get("items"), array.get(i)));
            }
        }
        return result;
    }

    private static void coerceMembers(JsonNode schema, ObjectNode object) {
        Set<String> required = new HashSet<>();
        schema.path("required").forEach(name -> required.add(name.asString("")));
        for (var property : schema.path("properties").properties()) {
            String key = property.getKey();
            JsonNode member = object.get(key);
            if (member == null) {
                continue;
            }
            // A null for an optional property that does not allow null means "left out".
            if (member.isNull() && !required.contains(key) && !allowsNull(property.getValue())) {
                object.remove(key);
            } else {
                object.set(key, coerce(property.getValue(), member));
            }
        }
    }

    private static boolean allowsNull(JsonNode schema) {
        List<String> types = types(schema);
        return types.isEmpty() || types.contains("null");
    }

    /** One value converted to a type; the same instance when it does not convert. */
    private static JsonNode coercePrimitive(JsonNode value, String type, JsonNode schema) {
        switch (type) {
            case "number", "integer" -> {
                if (value.isString()) {
                    try {
                        BigDecimal number = new BigDecimal(value.asString().strip());
                        if (type.equals("number")) {
                            return NODES.numberNode(number);
                        }
                        if (number.signum() == 0 || number.stripTrailingZeros().scale() <= 0) {
                            return NODES.numberNode(number.toBigIntegerExact());
                        }
                    } catch (NumberFormatException | ArithmeticException e) {
                        // Not a number: leave it for the check to report.
                    }
                }
            }
            case "boolean" -> {
                if (value.isString()) {
                    String text = value.asString().strip();
                    if (text.equalsIgnoreCase("true")) {
                        return NODES.booleanNode(true);
                    }
                    if (text.equalsIgnoreCase("false")) {
                        return NODES.booleanNode(false);
                    }
                }
            }
            case "string" -> {
                if (value.isNumber() || value.isBoolean()) {
                    return NODES.stringNode(value.asString());
                }
            }
            case "array" -> {
                // A single value where a list belongs.
                if (!value.isNull()) {
                    ArrayNode wrapped = NODES.arrayNode();
                    wrapped.add(value);
                    return wrapped;
                }
            }
            default -> {
                // Objects and null are not made up from other values.
            }
        }
        return value;
    }

    /** An enum value of the wrong type that reads the same as a member, such as 1 for "1". */
    private static JsonNode coerceEnum(JsonNode allowed, JsonNode value) {
        if (!value.isValueNode() || value.isNull()) {
            return value;
        }
        String text = value.asString();
        for (JsonNode member : allowed) {
            if (member.isValueNode() && !member.isNull() && member.asString().equals(text)) {
                return member.deepCopy();
            }
        }
        return value;
    }
}
