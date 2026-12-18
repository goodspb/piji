package com.goodspb.piji.coding.internal;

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
            return new Truncation(content, false, null, totalLines, totalBytes, totalLines, totalBytes, false);
        }
        if (utf8Length(lines.getFirst()) > MAX_BYTES) {
            return new Truncation("", true, "bytes", totalLines, totalBytes, 0, 0, true);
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
        return new Truncation(output, true, by, totalLines, totalBytes, kept.size(), utf8Length(output), false);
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
                firstLineExceedsLimit);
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
