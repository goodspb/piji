package com.goodspb.piji.ai.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Moves JSON between piji, which uses Jackson 3, and the vendor SDKs, which are built on Jackson 2. */
final class SdkJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SdkJson() {}

    /**
     * Converts a value to a Jackson 2 tree.
     *
     * @param node the value
     * @return the same value, for an SDK
     */
    static com.fasterxml.jackson.databind.JsonNode toSdk(JsonNode node) {
        try {
            return MAPPER.readTree(node.toString());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not valid JSON: " + node, e);
        }
    }

    /**
     * Converts an object to the map form that some SDKs take. Its values stay trees, so nothing in them changes.
     *
     * @param node the object
     * @return its fields, in order
     */
    static Map<String, Object> toSdkMap(JsonNode node) {
        var map = new LinkedHashMap<String, Object>();
        toSdk(node).properties().forEach(field -> map.put(field.getKey(), field.getValue()));
        return Collections.unmodifiableMap(map);
    }

    /**
     * Writes a value from an SDK as JSON.
     *
     * @param value a tree, or maps, lists and simple values
     * @return the JSON text
     */
    static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot be written as JSON", e);
        }
    }
}
