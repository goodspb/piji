package com.goodspb.piji.coding.session;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** Builds {@link SessionInfo} from a file's raw lines, as Pi's {@code buildSessionInfo} does. */
final class SessionInfos {

    private SessionInfos() {}

    /** Returns {@code null} if the file cannot be read or its first parsed line is not a header. */
    static @Nullable SessionInfo read(Path file) {
        SessionHeader header = null;
        int messageCount = 0;
        String firstMessage = "";
        var allMessages = new ArrayList<String>();
        long lastActivity = 0;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                JsonNode node = SessionJson.parse(line);
                if (node == null) {
                    continue;
                }
                if (header == null) {
                    header = SessionJson.header(node);
                    if (header == null) {
                        return null;
                    }
                    continue;
                }
                if (!"message".equals(node.path("type").asString(""))) {
                    continue;
                }
                messageCount++;
                JsonNode message = node.path("message");
                String role = message.path("role").asString("");
                if (!role.equals("user") && !role.equals("assistant") || !message.has("content")) {
                    continue;
                }
                lastActivity = Math.max(lastActivity, activityTime(node, message));
                String text = text(message.get("content"));
                if (text.isEmpty()) {
                    continue;
                }
                allMessages.add(text);
                if (firstMessage.isEmpty() && role.equals("user")) {
                    firstMessage = text;
                }
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        if (header == null) {
            return null;
        }
        Instant modified = lastActivity > 0 ? Instant.ofEpochMilli(lastActivity) : header.timestamp();
        return new SessionInfo(file, header.id(), header.cwd(), header.parentSession(), header.timestamp(),
                modified, messageCount, firstMessage.isEmpty() ? "(no messages)" : firstMessage,
                String.join(" ", allMessages));
    }

    /** The message's own epoch-millisecond timestamp, else the entry's ISO timestamp. */
    private static long activityTime(JsonNode entry, JsonNode message) {
        JsonNode own = message.get("timestamp");
        if (own != null && own.isNumber()) {
            return own.asLong();
        }
        try {
            return Instant.parse(entry.path("timestamp").asString("")).toEpochMilli();
        } catch (DateTimeParseException e) {
            return 0;
        }
    }

    private static String text(JsonNode content) {
        if (content.isString()) {
            return content.asString();
        }
        var parts = new ArrayList<String>();
        for (JsonNode block : content) {
            if ("text".equals(block.path("type").asString("")) && block.path("text").isString()) {
                parts.add(block.get("text").asString());
            }
        }
        return String.join(" ", parts);
    }
}
