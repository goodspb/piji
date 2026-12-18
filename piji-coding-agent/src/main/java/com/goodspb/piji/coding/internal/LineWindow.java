package com.goodspb.piji.coding.internal;

import com.goodspb.piji.ai.CancellationToken;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.jspecify.annotations.Nullable;

/**
 * Selects a range of lines from a text file without loading all of it, a port of Pi's
 * {@code selectLinesFromStream}. Only the lines truncation can show are kept; the rest are counted. Invalid
 * UTF-8 decodes to replacement characters.
 *
 * @param totalFileLines lines in the file, counted as {@code text.split("\n")} would
 * @param truncation the selected lines after head truncation, with totals of the whole selection
 * @param firstLineBytes UTF-8 bytes of the first selected line
 */
public record LineWindow(int totalFileLines, Truncation truncation, long firstLineBytes) {

    /**
     * Reads the selected lines of a file.
     *
     * @param file the file
     * @param startLine the first line, from 0
     * @param limit the most lines to select, or {@code null} for all
     * @param cancel checked between chunks
     * @return the selection
     * @throws IOException if the file cannot be read
     * @throws CancellationException if cancelled while reading
     */
    public static LineWindow read(Path file, int startLine, @Nullable Integer limit, CancellationToken cancel)
            throws IOException {
        long endLine = limit == null ? Long.MAX_VALUE : (long) startLine + limit;
        var selector = new Selector(startLine, endLine);
        try (Reader reader = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8)) {
            char[] buffer = new char[16 * 1024];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                if (cancel.isCancelled()) {
                    throw new CancellationException("Operation aborted");
                }
                selector.accept(buffer, read);
            }
        }
        return selector.finish();
    }

    /** The per-character state machine. */
    private static final class Selector {
        private final long startLine;
        private final long endLine;
        private final List<String> stored = new ArrayList<>();
        private final StringBuilder piece = new StringBuilder();
        private long storedBytes;
        private boolean pastCaps;
        private boolean storing = true;
        private long line;
        private long lineBytes;
        private boolean lineHasText;
        private int selectedLines;
        private long selectedBytes;
        private long firstLineBytes;
        private boolean lastLineEmpty = true;

        Selector(long startLine, long endLine) {
            this.startLine = startLine;
            this.endLine = endLine;
        }

        private boolean selected() {
            return line >= startLine && line < endLine;
        }

        void accept(char[] buffer, int length) {
            for (int i = 0; i < length; i++) {
                char c = buffer[i];
                if (c == '\n') {
                    if (selected()) {
                        finishLine();
                    }
                    line++;
                } else if (selected()) {
                    lineHasText = true;
                    // A line over the byte cap is never shown: keep only enough of it to know that.
                    if (storing && lineBytes <= Truncation.MAX_BYTES) {
                        piece.append(c);
                    }
                    lineBytes += Truncation.utf8Length(c);
                }
            }
        }

        private void finishLine() {
            if (selectedLines == 0) {
                firstLineBytes = lineBytes;
            }
            selectedBytes += lineBytes + (selectedLines > 0 ? 1 : 0);
            if (storing) {
                // Keep one line past the caps, so truncation decides as it would for the whole text.
                if (stored.size() > Truncation.MAX_LINES || storedBytes > Truncation.MAX_BYTES) {
                    pastCaps = true;
                }
                storedBytes += Truncation.utf8Length(piece) + (stored.isEmpty() ? 0 : 1);
                stored.add(piece.toString());
            }
            selectedLines++;
            lastLineEmpty = !lineHasText;
            piece.setLength(0);
            storing = !pastCaps;
            lineBytes = 0;
            lineHasText = false;
        }

        LineWindow finish() {
            if (selected()) {
                finishLine();
            }
            int countedLines = selectedBytes == 0 ? 0 : selectedLines - (lastLineEmpty ? 1 : 0);
            Truncation truncation = Truncation.head(String.join("\n", stored)).withTotals(countedLines, selectedBytes);
            return new LineWindow(Math.toIntExact(line + 1), truncation, firstLineBytes);
        }
    }
}
