package com.goodspb.piji.cli;

import java.util.HashMap;
import org.jline.reader.impl.LineReaderImpl;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jspecify.annotations.Nullable;

/**
 * JLine's line reader with a line above the prompt that can change while the user types. The line is part of the
 * prompt, so JLine redraws it in place and keeps it under the output printed above. It is taken off before a read
 * ends, so it never stays in the scrollback.
 */
final class PromptReader extends LineReaderImpl {

    /** Below this height JLine shows the prompt and the text on one row, which leaves no room for a line above. */
    private static final int MIN_ROWS = 4;

    private AttributedString plainPrompt = AttributedString.EMPTY;
    private @Nullable String above;

    PromptReader(Terminal terminal, String appName) {
        super(terminal, appName, new HashMap<>());
        setHistory(new DefaultHistory());
    }

    /** Whether the terminal can redraw a line; a dumb one cannot, and {@link #showAbove} does nothing there. */
    boolean canShowAbove() {
        String type = terminal.getType();
        return type != null && !type.startsWith(Terminal.TYPE_DUMB);
    }

    /**
     * Shows a line above the prompt, now if a line is being read and otherwise from the next read on.
     *
     * @param line the line, which may be styled, or {@code null} for none
     */
    void showAbove(@Nullable String line) {
        if (!canShowAbove()) {
            return;
        }
        lock.lock();
        try {
            above = line;
            if (reading) {
                prompt = decorated();
                redisplay(true);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void setPrompt(@Nullable String text) {
        lock.lock();
        try {
            super.setPrompt(text);
            plainPrompt = prompt;
            prompt = decorated();
        } finally {
            lock.unlock();
        }
    }

    /** Draws the prompt and the text a last time when a read ends, however it ends. */
    @Override
    protected void cleanup() {
        prompt = plainPrompt;
        super.cleanup();
    }

    private AttributedString decorated() {
        int rows = terminal.getSize().getRows();
        if (above == null || (rows > 0 && rows < MIN_ROWS)) {
            return plainPrompt;
        }
        return new AttributedStringBuilder().append(AttributedString.fromAnsi(above)).append("\n")
                .append(plainPrompt).toAttributedString();
    }
}
