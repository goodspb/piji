package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.session.AppMessageCodec;
import com.goodspb.piji.session.MessageJson;
import com.goodspb.piji.session.SessionEntryCodec;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Converts messages to and from Pi's JSON shape, like {@link MessageJson}, including the coding agent's own
 * {@link CodingMessage}s. Session files and the CLI's JSON mode both use it.
 */
public final class CodingMessageJson {

    private static final AppMessageCodec<CodingMessage.BashExecution> BASH = new AppMessageCodec<>("bashExecution",
            CodingMessage.BashExecution.class, CodingMessageJson::bash, CodingMessageJson::decodeBash);

    /** Converts the entries of a coding session. */
    public static final SessionEntryCodec ENTRIES = SessionEntryCodec.DEFAULT.withMessages(BASH);

    private CodingMessageJson() {}

    /**
     * Encodes a transcript message. An application message that is not a
     * {@link com.goodspb.piji.session.SessionMessage} or a {@link CodingMessage} becomes an object with only its
     * {@code role}.
     *
     * @param message the message
     * @return the JSON object
     */
    public static ObjectNode encode(AgentMessage message) {
        return message instanceof CodingMessage.BashExecution bash ? BASH.toJson(bash) : MessageJson.encode(message);
    }

    /**
     * Decodes a transcript message written by {@link #encode(AgentMessage)} or by Pi.
     *
     * @param node the JSON object
     * @return the message
     * @throws IllegalArgumentException if the object is not a message this class knows
     */
    public static AgentMessage decode(JsonNode node) {
        return BASH.kind().equals(node.path("role").asString("")) ? decodeBash(node) : MessageJson.decode(node);
    }

    private static ObjectNode bash(CodingMessage.BashExecution message) {
        var node = JsonNodeFactory.instance.objectNode().put("command", message.command())
                .put("output", message.output());
        if (message.exitCode() != null) {
            node.put("exitCode", message.exitCode());
        }
        node.put("cancelled", message.cancelled()).put("truncated", message.truncated());
        if (message.fullOutputPath() != null) {
            node.put("fullOutputPath", message.fullOutputPath());
        }
        if (message.fullOutputError() != null) {
            node.put("fullOutputError", message.fullOutputError());
        }
        node.put("timestamp", message.timestamp().toEpochMilli());
        if (message.excludeFromContext()) {
            node.put("excludeFromContext", true);
        }
        return node;
    }

    private static CodingMessage.BashExecution decodeBash(JsonNode node) {
        JsonNode exitCode = node.get("exitCode");
        return new CodingMessage.BashExecution(MessageJson.text(node, "command"), MessageJson.text(node, "output"),
                exitCode != null && exitCode.isIntegralNumber() ? Integer.valueOf(exitCode.asInt()) : null,
                node.path("cancelled").asBoolean(false), node.path("truncated").asBoolean(false),
                MessageJson.optionalText(node, "fullOutputPath"), MessageJson.optionalText(node, "fullOutputError"),
                node.path("excludeFromContext").asBoolean(false),
                Instant.ofEpochMilli(node.path("timestamp").asLong(0)));
    }
}
