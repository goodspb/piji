package com.goodspb.piji.coding.internal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Output truncation, a port of Pi's {@code truncate.ts}: limits on lines and UTF-8 bytes, whichever is hit
 * first. Lines are split on {@code \n}; a trailing newline does not count as an extra line.
 *
 * @param content the kept text
 * @param truncated whether anything was cut
 * @param truncatedBy {@code "lines"} or {@code "bytes"} when truncated, otherwise {@code null}
 * @param totalLines lines in the input
 * @param totalBytes UTF-8 bytes in the input
 * @param outputLines lines kept
 * @param outputBytes UTF-8 bytes kept
 * @param lastLinePartial whether tail truncation kept only the end of a line too long to keep whole
 * @param firstLineExceedsLimit whether nothing was kept because the first line alone is over the byte limit
 */
public record Truncation(
        String content,
        boolean truncated,
        @Nullable String truncatedBy,
        int totalLines,
        long totalBytes,
        int outputLines,
        long outputBytes,
        boolean lastLinePartial,
        boolean firstLineExceedsLimit) {

    /** The default line limit. */
    public static final int MAX_LINES = 2000;

    /** The default byte limit, 50 KB. */
    public static final int MAX_BYTES = 50 * 1024;

    /**
     * Keeps the start of the text: whole lines, as many as fit.
     *
     * @param content the text
     * @return the result
     */
    public static Truncation head(String content) {
        long totalBytes = utf8Length(content);
        List<String> lines = splitLines(content);
        int totalLines = lines.size();
        if (totalLines <= MAX_LINES && totalBytes <= MAX_BYTES) {
            return untruncated(content, totalLines, totalBytes);
        }
        if (utf8Length(lines.getFirst()) > MAX_BYTES) {
            return new Truncation("", true, "bytes", totalLines, totalBytes, 0, 0, false, true);
        }
        var kept = new ArrayList<String>();
        long bytes = 0;
        String by = "lines";
        for (int i = 0; i < lines.size() && i < MAX_LINES; i++) {
            long lineBytes = utf8Length(lines.get(i)) + (i > 0 ? 1 : 0);
            if (bytes + lineBytes > MAX_BYTES) {
                by = "bytes";
                break;
            }
            kept.add(lines.get(i));
            bytes += lineBytes;
        }
        if (kept.size() >= MAX_LINES) {
            by = "lines";
        }
        String output = String.join("\n", kept);
        return new Truncation(output, true, by, totalLines, totalBytes, kept.size(), utf8Length(output), false, false);
    }

    /**
     * Keeps the end of the text: whole lines, as many as fit. When not even the last line fits, or only
     * blank lines would be kept, the end of the last non-blank line that does not fit is kept instead.
     *
     * @param content the text
     * @return the result
     */
    public static Truncation tail(String content) {
        long totalBytes = utf8Length(content);
        List<String> lines = splitLines(content);
        int totalLines = lines.size();
        if (totalLines <= MAX_LINES && totalBytes <= MAX_BYTES) {
            return untruncated(content, totalLines, totalBytes);
        }
        var kept = new ArrayDeque<String>();
        long bytes = 0;
        String by = "lines";
        boolean partial = false;
        for (int i = lines.size() - 1; i >= 0 && kept.size() < MAX_LINES; i--) {
            String line = lines.get(i);
            long lineBytes = utf8Length(line) + (kept.isEmpty() ? 0 : 1);
            if (bytes + lineBytes > MAX_BYTES) {
                by = "bytes";
                long remaining = MAX_BYTES - bytes - (kept.isEmpty() ? 0 : 1);
                if (kept.isEmpty() || (!line.isBlank() && kept.stream().allMatch(String::isBlank) && remaining > 0)) {
                    String end = endBytes(line, remaining);
                    kept.addFirst(end);
                    bytes += lineBytes - utf8Length(line) + utf8Length(end);
                    partial = true;
                }
                break;
            }
            kept.addFirst(line);
            bytes += lineBytes;
        }
        if (kept.size() >= MAX_LINES && bytes <= MAX_BYTES) {
            by = "lines";
        }
        String output = String.join("\n", kept);
        return new Truncation(output, true, by, totalLines, totalBytes, kept.size(), utf8Length(output), partial,
                false);
    }

    private static Truncation untruncated(String content, int lines, long bytes) {
        return new Truncation(content, false, null, lines, bytes, lines, bytes, false, false);
    }

    /** The last {@code maxBytes} UTF-8 bytes of a string, starting at a character boundary. */
    private static String endBytes(String text, long maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        int start = (int) (bytes.length - Math.max(0, maxBytes));
        while (start < bytes.length && (bytes[start] & 0xc0) == 0x80) {
            start++;
        }
        return new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
    }

    /**
     * Returns a copy with other input totals, for callers that measured the input themselves.
     *
     * @param lines the input's line count
     * @param bytes the input's byte count
     * @return the copy
     */
    public Truncation withTotals(int lines, long bytes) {
        return new Truncation(content, truncated, truncatedBy, lines, bytes, outputLines, outputBytes,
                lastLinePartial, firstLineExceedsLimit);
    }

    /**
     * Returns a copy that says whether, and by what, the whole input was truncated, for callers that kept only
     * part of the input.
     *
     * @param truncated whether the whole input was truncated
     * @param truncatedBy what it was truncated by, or {@code null}
     * @param lines the input's line count
     * @param bytes the input's byte count
     * @return the copy
     */
    public Truncation withOutcome(boolean truncated, @Nullable String truncatedBy, int lines, long bytes) {
        return new Truncation(content, truncated, truncatedBy, lines, bytes, outputLines, outputBytes,
                lastLinePartial, firstLineExceedsLimit);
    }

    /**
     * Formats a byte count as Pi does: {@code 512B}, {@code 1.5KB}, {@code 2.0MB}.
     *
     * @param bytes the count
     * @return the formatted size
     */
    public static String formatSize(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1fKB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1fMB", bytes / (1024.0 * 1024.0));
    }

    /**
     * Counts the UTF-8 bytes of a string without encoding it.
     *
     * @param text the string
     * @return its UTF-8 length
     */
    public static long utf8Length(CharSequence text) {
        long bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            bytes += utf8Length(text.charAt(i));
        }
        return bytes;
    }

    /**
     * Counts the UTF-8 bytes one UTF-16 unit takes; a surrogate pair counts four in all.
     *
     * @param c the unit
     * @return 1 to 3
     */
    public static int utf8Length(char c) {
        if (c < 0x80) {
            return 1;
        }
        if (c < 0x800 || Character.isSurrogate(c)) {
            return 2;
        }
        return 3;
    }

    private static List<String> splitLines(String content) {
        if (content.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(List.of(content.split("\n", -1)));
        if (content.endsWith("\n")) {
            lines.removeLast();
        }
        return lines;
    }
}
