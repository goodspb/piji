package com.goodspb.piji.coding.session;

import com.goodspb.piji.session.MessageJson;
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

/** Reads the lines of a session file and converts its header, in Pi's format. */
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
