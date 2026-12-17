package com.goodspb.piji.ai.internal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Reads server-sent events from a UTF-8 byte stream, following pi's {@code SseDecoder}.
 *
 * <p>Lines end with LF, CRLF or CR, and a blank line ends an event. Lines starting with {@code :} are
 * comments. Several {@code data} lines are joined with {@code "\n"}. Only the {@code event} and {@code data}
 * fields are kept. A last event the stream ends without a blank line is still returned.
 */
public final class SseReader implements AutoCloseable {

    private static final char BOM = '﻿';

    private final BufferedReader reader;
    private boolean firstLine = true;

    /**
     * Wraps a byte stream; closing this reader closes it.
     *
     * @param input the response body
     */
    public SseReader(InputStream input) {
        this.reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
    }

    /**
     * Blocks until the next event is complete.
     *
     * @return the next event, or {@code null} at the end of the stream
     * @throws IOException if reading fails
     */
    public @Nullable SseEvent next() throws IOException {
        String event = null;
        List<String> data = new ArrayList<>();
        String line;
        while ((line = reader.readLine()) != null) {
            if (firstLine) {
                firstLine = false;
                if (!line.isEmpty() && line.charAt(0) == BOM) {
                    line = line.substring(1);
                }
            }
            if (line.isEmpty()) {
                if (event != null || !data.isEmpty()) {
                    return new SseEvent(event, String.join("\n", data));
                }
                continue;
            }
            if (line.charAt(0) == ':') {
                continue;
            }
            int colon = line.indexOf(':');
            String field = colon < 0 ? line : line.substring(0, colon);
            String value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }
            switch (field) {
                case "event" -> event = value;
                case "data" -> data.add(value);
                default -> {
                    // id, retry and unknown fields are not used by any provider.
                }
            }
        }
        return event != null || !data.isEmpty() ? new SseEvent(event, String.join("\n", data)) : null;
    }

    /**
     * Closes the underlying stream.
     *
     * @throws IOException if closing fails
     */
    @Override
    public void close() throws IOException {
        reader.close();
    }

    /**
     * One server-sent event.
     *
     * @param event the {@code event} field, or {@code null} if the event had none
     * @param data the {@code data} lines joined by {@code "\n"}; empty if there were none
     */
    public record SseEvent(@Nullable String event, String data) {}
}
