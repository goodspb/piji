package com.goodspb.piji.cli;

import java.util.function.UnaryOperator;
import org.jline.terminal.Terminal;
import org.jspecify.annotations.Nullable;

/**
 * Terminal styles for interactive output, after the roles of Pi's dark theme mapped to the 16 basic ANSI colors.
 * Each style turns off only its own attribute and restores itself after inner styles, so styles nest. Without
 * color every style returns its text as is.
 *
 * @param color whether to emit ANSI escapes
 */
record Theme(boolean color) {

    /** No escapes at all, for dumb terminals, {@code NO_COLOR} and tests. */
    static final Theme PLAIN = new Theme(false);

    /** Colors and attributes. */
    static final Theme ANSI = new Theme(true);

    private static final String ESC = "\u001b[";
    private static final String FG_OFF = "39";

    /**
     * Picks the theme for a terminal: plain on a dumb terminal or when {@code NO_COLOR} is set (no-color.org).
     *
     * @param terminal the terminal output goes to
     * @param env the environment
     * @return the theme
     */
    static Theme of(Terminal terminal, UnaryOperator<@Nullable String> env) {
        String noColor = env.apply("NO_COLOR");
        boolean dumb = terminal.getType() == null || terminal.getType().startsWith(Terminal.TYPE_DUMB);
        return dumb || (noColor != null && !noColor.isEmpty()) ? PLAIN : ANSI;
    }

    String bold(String text) {
        return wrap("1", "22", text);
    }

    String italic(String text) {
        return wrap("3", "23", text);
    }

    String underline(String text) {
        return wrap("4", "24", text);
    }

    String strike(String text) {
        return wrap("9", "29", text);
    }

    /** Secondary text: tool output, hints, borders. */
    String muted(String text) {
        return wrap("90", FG_OFF, text);
    }

    /** Thinking text, which Pi shows in a muted italic. */
    String thinking(String text) {
        return italic(muted(text));
    }

    /** List bullets and inline code. */
    String accent(String text) {
        return wrap("35", FG_OFF, text);
    }

    String heading(String text) {
        return wrap("33", FG_OFF, text);
    }

    String link(String text) {
        return wrap("34", FG_OFF, text);
    }

    /** Code block lines and added diff lines. */
    String green(String text) {
        return wrap("32", FG_OFF, text);
    }

    /** Errors and removed diff lines. */
    String error(String text) {
        return wrap("31", FG_OFF, text);
    }

    String warning(String text) {
        return wrap("33", FG_OFF, text);
    }

    private String wrap(String on, String off, String text) {
        if (!color || text.isEmpty()) {
            return text;
        }
        // An inner style that turns the same attribute off (bold in a heading, code color in a link) would end
        // this one early; turn it back on after each such reset.
        String start = ESC + on + "m";
        String end = ESC + off + "m";
        return start + text.replace(end, end + start) + end;
    }
}
