package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.coding.session.SessionEntry.BranchSummaryEntry;
import com.goodspb.piji.coding.session.SessionEntry.CompactionEntry;
import com.goodspb.piji.coding.session.SessionEntry.CustomEntry;
import com.goodspb.piji.coding.session.SessionEntry.CustomMessageEntry;
import com.goodspb.piji.coding.session.SessionEntry.LabelEntry;
import com.goodspb.piji.coding.session.SessionEntry.MessageEntry;
import com.goodspb.piji.coding.session.SessionEntry.ModelChangeEntry;
import com.goodspb.piji.coding.session.SessionEntry.ThinkingLevelChangeEntry;
import com.goodspb.piji.coding.session.SessionEntry.UnknownEntry;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Encodes and decodes the lines of a session file, in Pi's format. */
final class SessionJson {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    /** Like JavaScript's {@code Date.toISOString()}: always three fraction digits. */
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private SessionJson() {}

    /** Parses one line, or returns {@code null} for a blank or malformed line, which Pi skips. */
    static @Nullable JsonNode parse(String line) {
        if (line.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(line);
            return node instanceof ObjectNode ? node : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    static String line(JsonNode node) {
        return MAPPER.writeValueAsString(node);
    }

    static String iso(Instant time) {
        return ISO.format(time);
    }

    /** Returns the header if the object is one: {@code type} is {@code session} and {@code id} a string. */
    static @Nullable SessionHeader header(JsonNode node) {
        if (!"session".equals(node.path("type").asString("")) || !node.path("id").isString()) {
            return null;
        }
        return new SessionHeader(node.path("version").asInt(1), node.get("id").asString(), time(node),
                node.path("cwd").asString(""), MessageJson.optionalText(node, "parentSession"));
    }

    static ObjectNode encode(SessionHeader header) {
        var node = NODES.objectNode().put("type", "session").put("version", header.version())
                .put("id", header.id()).put("timestamp", iso(header.timestamp())).put("cwd", header.cwd());
        if (header.parentSession() != null) {
            node.put("parentSession", header.parentSession());
        }
        return node;
    }

    static JsonNode encode(SessionEntry entry) {
        if (entry instanceof UnknownEntry unknown) {
            return unknown.raw();
        }
        var node = NODES.objectNode().put("type", type(entry)).put("id", entry.id());
        if (entry.parentId() == null) {
            node.putNull("parentId");
        } else {
            node.put("parentId", entry.parentId());
        }
        node.put("timestamp", iso(entry.timestamp()));
        switch (entry) {
            case MessageEntry e -> node.set("message", MessageJson.encode(e.message()));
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
     * Decodes an entry line. A line without a string {@code type} and {@code id} is not an entry. A known type
     * whose fields piji cannot read, or a message role piji does not know, becomes an {@link UnknownEntry} so
     * the tree keeps its shape.
     */
    static @Nullable SessionEntry decode(JsonNode node) {
        if (!node.path("type").isString() || !node.path("id").isString()) {
            return null;
        }
        String type = node.get("type").asString();
        String id = node.get("id").asString();
        String parentId = MessageJson.optionalText(node, "parentId");
        Instant timestamp = time(node);
        try {
            return switch (type) {
                case "message" -> new MessageEntry(id, parentId, timestamp, MessageJson.decode(node.path("message")));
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
