package com.goodspb.piji.ai.internal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
}
