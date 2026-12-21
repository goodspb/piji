package com.goodspb.piji.cli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/**
 * Reads strict JSONL records, as Pi's {@code attachJsonlLineReader}: records end at LF only, and a CR before the
 * LF is dropped. Unlike {@link java.io.BufferedReader#readLine()}, a lone CR does not end a record, so the
 * framing matches what clients write.
 */
final class JsonlReader {

    private final InputStream in;

    JsonlReader(InputStream in) {
        this.in = in;
    }

    /**
     * Reads the next record.
     *
     * @return the record without its line ending, or {@code null} at the end of the input; a last record
     *     without a line ending is still returned
     * @throws IOException if the input cannot be read
     */
    @Nullable String next() throws IOException {
        var line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                return decode(line);
            }
            line.write(b);
        }
        return line.size() == 0 ? null : decode(line);
    }

    private static String decode(ByteArrayOutputStream line) {
        String text = line.toString(StandardCharsets.UTF_8);
        return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
    }
}
