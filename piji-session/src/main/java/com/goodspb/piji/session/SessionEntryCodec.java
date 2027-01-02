package com.goodspb.piji.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.session.SessionEntry.BranchSummaryEntry;
import com.goodspb.piji.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.session.SessionEntry.CustomEntry;
import com.goodspb.piji.session.SessionEntry.CustomMessageEntry;
import com.goodspb.piji.session.SessionEntry.LabelEntry;
import com.goodspb.piji.session.SessionEntry.MessageEntry;
import com.goodspb.piji.session.SessionEntry.ModelChangeEntry;
import com.goodspb.piji.session.SessionEntry.ThinkingLevelChangeEntry;
import com.goodspb.piji.session.SessionEntry.UnknownEntry;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Converts session entries to and from JSON: the same object that is one line of a session file. A
 * {@link SessionStore} can keep each entry as that text.
 *
 * <p>An entry of a type this codec does not know, or whose message it cannot read, becomes an {@link UnknownEntry}
 * that is written back unchanged, so a newer or differently configured program loses nothing.
 */
public final class SessionEntryCodec {

    /** Knows model messages and {@link SessionMessage}s, but no application's own messages. */
    public static final SessionEntryCodec DEFAULT = new SessionEntryCodec(Map.of());

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    /** Like JavaScript's {@code Date.toISOString()}: always three fraction digits. */
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final Map<String, AppMessageCodec<?>> messages;

    private SessionEntryCodec(Map<String, AppMessageCodec<?>> messages) {
        this.messages = Map.copyOf(messages);
    }

    /**
     * Adds kinds of application messages.
     *
     * @param codecs how to store each kind; one for a kind already added replaces it
     * @return a codec that also knows these messages
     */
    public SessionEntryCodec withMessages(AppMessageCodec<?>... codecs) {
        var all = new HashMap<>(messages);
        for (AppMessageCodec<?> codec : codecs) {
            all.put(codec.kind(), codec);
        }
        return new SessionEntryCodec(all);
    }

    /**
     * Writes an entry as one line of JSON.
     *
     * @param entry the entry
     * @return the JSON text, without line breaks
     * @throws IllegalArgumentException if the entry holds an application message of a kind that was not added
     */
    public String write(SessionEntry entry) {
        return MAPPER.writeValueAsString(encode(entry));
    }

    /**
     * Reads an entry written by {@link #write}.
     *
     * @param json the JSON text
     * @return the entry
     * @throws SessionException if the text is not a session entry
     */
    public SessionEntry read(String json) {
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new SessionException("Not a session entry: " + e.getOriginalMessage(), e);
        }
        return decode(node).orElseThrow(() -> new SessionException("Not a session entry: no type or id"));
    }

    /**
     * Encodes an entry.
     *
     * @param entry the entry
     * @return the JSON object
     * @throws IllegalArgumentException if the entry holds an application message of a kind that was not added
     */
    public JsonNode encode(SessionEntry entry) {
        if (entry instanceof UnknownEntry unknown) {
            return unknown.raw();
        }
        var node = NODES.objectNode().put("type", type(entry)).put("id", entry.id());
        if (entry.parentId() == null) {
            node.putNull("parentId");
        } else {
            node.put("parentId", entry.parentId());
        }
        node.put("timestamp", ISO.format(entry.timestamp()));
        switch (entry) {
            case MessageEntry e -> node.set("message", encodeMessage(e.message()));
            case ThinkingLevelChangeEntry e -> node.put("thinkingLevel", e.thinkingLevel());
            case ModelChangeEntry e -> node.put("provider", e.provider()).put("modelId", e.modelId());
            case CompactionEntry e -> {
                node.put("summary", e.summary()).put("firstKeptEntryId", e.firstKeptEntryId())
                        .put("tokensBefore", e.tokensBefore());
                if (e.details() != null) {
                    node.set("details", e.details());
                }
                if (e.systemMessage() != null) {
                    node.set("systemMessage", MessageJson.encode(e.systemMessage()));
                }
            }
            case BranchSummaryEntry e -> node.put("fromId", e.fromId()).put("summary", e.summary());
            case CustomEntry e -> {
                node.put("customType", e.customType());
                if (e.data() != null) {
                    node.set("data", e.data());
                }
            }
            case CustomMessageEntry e -> {
                node.put("customType", e.customType());
                node.set("content", MessageJson.contents(e.content()));
                if (e.details() != null) {
                    node.set("details", e.details());
                }
                node.put("display", e.display());
            }
            case LabelEntry e -> {
                node.put("targetId", e.targetId());
                if (e.label() != null) {
                    node.put("label", e.label());
                }
            }
            case UnknownEntry e -> throw new AssertionError("handled above");
        }
        return node;
    }

    /**
     * Decodes an entry.
     *
     * @param node the JSON value
     * @return the entry, or empty if the value is not an object with a string {@code type} and {@code id}
     */
    public Optional<SessionEntry> decode(JsonNode node) {
        if (!node.path("type").isString() || !node.path("id").isString()) {
            return Optional.empty();
        }
        return Optional.of(decodeEntry(node));
    }

    private SessionEntry decodeEntry(JsonNode node) {
        String type = node.get("type").asString();
        String id = node.get("id").asString();
        String parentId = MessageJson.optionalText(node, "parentId");
        Instant timestamp = time(node);
        try {
            return switch (type) {
                case "message" -> new MessageEntry(id, parentId, timestamp, decodeMessage(node.path("message")));
                case "thinking_level_change" -> new ThinkingLevelChangeEntry(id, parentId, timestamp,
                        MessageJson.text(node, "thinkingLevel"));
                case "model_change" -> new ModelChangeEntry(id, parentId, timestamp,
                        MessageJson.text(node, "provider"), MessageJson.text(node, "modelId"));
                case "compaction" -> new CompactionEntry(id, parentId, timestamp, MessageJson.text(node, "summary"),
                        MessageJson.text(node, "firstKeptEntryId"), node.path("tokensBefore").asLong(0),
                        systemMessage(node.get("systemMessage")), node.get("details"));
                case "branch_summary" -> new BranchSummaryEntry(id, parentId, timestamp,
                        node.path("fromId").asString("root"), node.path("summary").asString(""));
                case "custom" -> new CustomEntry(id, parentId, timestamp, MessageJson.text(node, "customType"),
                        MessageJson.optionalNode(node, "data"));
                case "custom_message" -> new CustomMessageEntry(id, parentId, timestamp,
                        MessageJson.text(node, "customType"), MessageJson.userContents(node.get("content")),
                        MessageJson.optionalNode(node, "details"), node.path("display").asBoolean(true));
                case "label" -> new LabelEntry(id, parentId, timestamp, MessageJson.text(node, "targetId"),
                        MessageJson.optionalText(node, "label"));
                default -> new UnknownEntry(id, parentId, timestamp, type, node.deepCopy());
            };
        } catch (IllegalArgumentException e) {
            return new UnknownEntry(id, parentId, timestamp, type, node.deepCopy());
        }
    }

    private ObjectNode encodeMessage(AgentMessage message) {
        if (message instanceof AppMessage app && !(message instanceof SessionMessage)) {
            AppMessageCodec<?> codec = messages.get(app.kind());
            if (codec == null) {
                throw new IllegalArgumentException("Cannot store a message of kind " + app.kind()
                        + ": add an AppMessageCodec for it to the SessionEntryCodec");
            }
            return codec.toJson(app);
        }
        return MessageJson.encode(message);
    }

    private AgentMessage decodeMessage(JsonNode node) {
        AppMessageCodec<?> codec = messages.get(node.path("role").asString(""));
        return codec == null ? MessageJson.decode(node) : codec.decode().apply(node);
    }

    private static @Nullable SystemMessage systemMessage(@Nullable JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (MessageJson.decode(node) instanceof LlmMessage(SystemMessage system)) {
            return system;
        }
        throw new IllegalArgumentException("systemMessage is not a system message");
    }

    private static String type(SessionEntry entry) {
        return switch (entry) {
            case MessageEntry e -> "message";
            case ThinkingLevelChangeEntry e -> "thinking_level_change";
            case ModelChangeEntry e -> "model_change";
            case CompactionEntry e -> "compaction";
            case BranchSummaryEntry e -> "branch_summary";
            case CustomEntry e -> "custom";
            case CustomMessageEntry e -> "custom_message";
            case LabelEntry e -> "label";
            case UnknownEntry e -> e.type();
        };
    }

    private static Instant time(JsonNode node) {
        JsonNode value = node.get("timestamp");
        if (value == null) {
            return Instant.EPOCH;
        }
        if (value.isNumber()) {
            return Instant.ofEpochMilli(value.asLong());
        }
        try {
            return Instant.parse(value.asString(""));
        } catch (DateTimeParseException e) {
            return Instant.EPOCH;
        }
    }
}
