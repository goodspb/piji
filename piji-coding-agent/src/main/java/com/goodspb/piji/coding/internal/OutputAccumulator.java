package com.goodspb.piji.coding.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jspecify.annotations.Nullable;

/**
 * Collects command output, a port of Pi's {@code OutputAccumulator}: it counts all of it, keeps a rolling
 * tail for tail truncation, and once the output exceeds the limits writes all of it, from the start, to a
 * temporary file. Invalid UTF-8 decodes to replacement characters. Thread-safe.
 */
public final class OutputAccumulator {

    /** Enough tail to fill the byte limit, since each character takes at least one byte. */
    private static final int MAX_TAIL_CHARS = 2 * Truncation.MAX_BYTES;

    private final String tempFilePrefix;
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private final StringBuilder tail = new StringBuilder();
    private ByteBuffer leftover = ByteBuffer.allocate(0);
    private long totalBytes;
    private int completedLines;
    private boolean openLine;
    private long currentLineBytes;
    private long lastCompletedLineBytes;
    private boolean finished;
    private @Nullable Path file;
    private @Nullable OutputStream fileOut;
    private @Nullable String fileError;

    /**
     * A view of the output so far.
     *
     * @param content the tail, truncated
     * @param truncation what was cut, with totals of the whole output
     * @param fullOutputPath the temporary file holding all output, once truncated
     * @param fullOutputError why the full output could not be saved, if it failed
     * @param lastLineBytes UTF-8 bytes of the last line
     */
    public record Snapshot(
            String content,
            Truncation truncation,
            @Nullable Path fullOutputPath,
            @Nullable String fullOutputError,
            long lastLineBytes) {}

    /**
     * Creates an accumulator.
     *
     * @param tempFilePrefix the prefix of the temporary file's name
     */
    public OutputAccumulator(String tempFilePrefix) {
        this.tempFilePrefix = tempFilePrefix;
    }

    /**
     * Adds output.
     *
     * @param data the bytes
     * @param length how many of them
     */
    public synchronized void append(byte[] data, int length) {
        if (finished) {
            return;
        }
        ByteBuffer input = ByteBuffer.allocate(leftover.remaining() + length);
        input.put(leftover).put(data, 0, length).flip();
        decode(input, false);
        leftover = ByteBuffer.allocate(input.remaining()).put(input).flip();
        if (fileOut != null || fileError != null || overLimits()) {
            writeToFile(data, length);
        } else {
            pending.write(data, 0, length);
        }
    }

    /** Ends the output: decodes what is left and closes the temporary file. */
    public synchronized void finish() {
        if (finished) {
            return;
        }
        finished = true;
        decode(leftover, true);
        if (overLimits()) {
            writeToFile(new byte[0], 0);
        }
        if (fileOut != null) {
            try {
                fileOut.close();
            } catch (IOException e) {
                fileError = "Could not write " + file + ": " + e.getMessage();
            }
            fileOut = null;
        }
    }

    /**
     * Returns the output so far.
     *
     * @return the snapshot
     */
    public synchronized Snapshot snapshot() {
        Truncation tailCut = Truncation.tail(tail.toString());
        int totalLines = completedLines + (openLine ? 1 : 0);
        boolean truncated = totalLines > Truncation.MAX_LINES || totalBytes > Truncation.MAX_BYTES;
        String by = null;
        if (truncated) {
            by = tailCut.truncatedBy() != null
                    ? tailCut.truncatedBy()
                    : totalBytes > Truncation.MAX_BYTES ? "bytes" : "lines";
        }
        Truncation truncation = tailCut.withOutcome(truncated, by, totalLines, totalBytes);
        return new Snapshot(truncation.content(), truncation, fileError == null ? file : null, fileError,
                openLine ? currentLineBytes : lastCompletedLineBytes);
    }

    private boolean overLimits() {
        return completedLines + (openLine ? 1 : 0) > Truncation.MAX_LINES || totalBytes > Truncation.MAX_BYTES;
    }

    private void decode(ByteBuffer input, boolean endOfInput) {
        CharBuffer out = CharBuffer.allocate(Math.max(16, input.remaining() * 2));
        decoder.decode(input, out, endOfInput);
        if (endOfInput) {
            decoder.flush(out);
        }
        out.flip();
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            totalBytes += Truncation.utf8Length(c);
            if (c == '\n') {
                completedLines++;
                openLine = false;
                lastCompletedLineBytes = currentLineBytes;
                currentLineBytes = 0;
            } else {
                openLine = true;
                currentLineBytes += Truncation.utf8Length(c);
            }
        }
        tail.append(out);
        if (tail.length() > MAX_TAIL_CHARS) {
            tail.delete(0, tail.length() - MAX_TAIL_CHARS);
        }
    }

    /** Writes to the temporary file, creating it with everything collected so far on first use. */
    private void writeToFile(byte[] data, int length) {
        if (fileError != null) {
            return;
        }
        try {
            if (fileOut == null) {
                file = Files.createTempFile(tempFilePrefix + "-", ".log");
                fileOut = Files.newOutputStream(file);
                pending.writeTo(fileOut);
                pending.reset();
            }
            fileOut.write(data, 0, length);
        } catch (IOException e) {
            fileError = "Could not write " + (file == null ? "a temporary file" : file) + ": " + e.getMessage();
        }
    }
}
