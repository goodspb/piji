package com.goodspb.piji.ai.internal;

import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The OpenAI Responses data kept in the signature of assistant text, in pi's {@code TextSignatureV1} format:
 * {@code {"v":1,"id":"msg_...","phase":"final_answer"}}. A signature that is not such JSON is taken as a
 * bare message id, as older pi sessions stored it.
 *
 * @param id the output message id
 * @param phase {@code commentary} or {@code final_answer}, or {@code null} when the model gave none
 */
public record TextSignature(String id, @Nullable String phase) {

    /** Text written between tool calls to show progress. */
    public static final String COMMENTARY = "commentary";

    /** The final answer of a turn. */
    public static final String FINAL_ANSWER = "final_answer";

    /**
     * Parses a text signature.
     *
     * @param signature the signature, possibly {@code null}
     * @return the parsed signature, or {@code null} when there is none
     */
    public static @Nullable TextSignature parse(@Nullable String signature) {
        if (signature == null || signature.isEmpty()) {
            return null;
        }
        if (signature.startsWith("{")) {
            try {
                JsonNode node = Json.MAPPER.readTree(signature);
                JsonNode id = node.path("id");
                if (node.path("v").asInt(0) == 1 && id.isString()) {
                    String phase = node.path("phase").asString("");
                    boolean known = phase.equals(COMMENTARY) || phase.equals(FINAL_ANSWER);
                    return new TextSignature(id.asString(), known ? phase : null);
                }
            } catch (JacksonException e) {
                // Not JSON: a bare id.
            }
        }
        return new TextSignature(signature, null);
    }

    /**
     * Encodes this signature as JSON.
     *
     * @return the signature string to store on the text block
     */
    public String encode() {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("v", 1);
        node.put("id", id);
        if (phase != null) {
            node.put("phase", phase);
        }
        return Json.MAPPER.writeValueAsString(node);
    }
}
