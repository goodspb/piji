package com.goodspb.piji.session;

import com.goodspb.piji.agent.AppMessage;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Stores one kind of an application's own messages as JSON. Register it with
 * {@link SessionEntryCodec#withMessages(AppMessageCodec...)}.
 *
 * @param <T> the message type
 * @param kind the {@link AppMessage#kind() kind} of the messages, stored as their {@code role}
 * @param type the message type
 * @param encode writes the fields of a message; {@code role} is added
 * @param decode reads the fields, including {@code role}; an {@link IllegalArgumentException} means they cannot be
 *     read, and the entry is kept as an {@link SessionEntry.UnknownEntry}
 */
public record AppMessageCodec<T extends AppMessage>(
        String kind, Class<T> type, Function<T, ObjectNode> encode, Function<JsonNode, T> decode) {

    /**
     * Encodes a message with its {@code role}.
     *
     * @param message a message of this codec's type
     * @return the JSON object
     * @throws ClassCastException if the message has another type
     */
    public ObjectNode toJson(AppMessage message) {
        ObjectNode fields = encode.apply(type.cast(message));
        // The role comes first, as in every other message.
        ObjectNode node = fields.objectNode().put("role", kind);
        node.setAll(fields);
        return node.put("role", kind);
    }
}
