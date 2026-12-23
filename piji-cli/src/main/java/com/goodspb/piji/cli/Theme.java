package com.goodspb.piji.cli;

import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import org.jline.terminal.Terminal;
import org.jspecify.annotations.Nullable;

/**
 * Terminal styles for interactive output, with the colors of Pi's dark theme. Like Pi, colors are sent as 24-bit
 * RGB when the terminal supports it and as the nearest 256-color index otherwise, never as one of the 16 basic
 * colors, which terminal color schemes redefine (Solarized makes bright black the background color). Each style
 * turns off only its own attribute and restores itself after inner styles, so styles nest. Without color every
 * style returns its text as is.
 *
 * @param colors how colors are sent
 */
record Theme(Colors colors) {

    /** How a theme sends colors. */
    enum Colors {
        /** No escapes at all. */
        NONE,
        /** 256-color indexes ({@code 38;5;n}). */
        INDEXED,
        /** 24-bit RGB ({@code 38;2;r;g;b}). */
        TRUE_COLOR
    }

    /** No escapes at all, for dumb terminals, {@code NO_COLOR} and tests. */
    static final Theme PLAIN = new Theme(Colors.NONE);

    /** 256-color escapes. */
    static final Theme ANSI = new Theme(Colors.INDEXED);

    /** 24-bit color escapes. */
    static final Theme TRUE_COLOR = new Theme(Colors.TRUE_COLOR);

    private static final String ESC = "\u001b[";
    private static final String FG_OFF = "39";

    // Pi's dark theme (okhsl values in dark.json) as RGB, with the 256-color index Pi picks for each.
    private static final Rgb MUTED = new Rgb(157, 165, 169, 145);
    private static final Rgb THINKING = new Rgb(150, 160, 164, 109);
    private static final Rgb VIOLET = new Rgb(167, 152, 215, 140);
    private static final Rgb BLUE = new Rgb(105, 173, 208, 74);
    private static final Rgb GREEN = new Rgb(104, 183, 141, 72);
    private static final Rgb RED = new Rgb(234, 127, 129, 174);
    private static final Rgb YELLOW = new Rgb(205, 154, 34, 172);
    /** Near Pi's {@code bashMode} color, a light mint. */
    private static final Rgb MINT = new Rgb(95, 215, 175, 79);

    private static final List<String> TRUE_COLOR_PROGRAMS = List.of("rex", "kitty", "ghostty", "wezterm",
            "warpterminal", "iterm.app", "alacritty", "vscode", "zed", "herdr");

    private static final List<String> TRUE_COLOR_VARIABLES = List.of("KITTY_WINDOW_ID", "GHOSTTY_RESOURCES_DIR",
            "WEZTERM_PANE", "WARP_SESSION_ID", "WARP_TERMINAL_SESSION_UUID", "ITERM_SESSION_ID", "WT_SESSION",
            "ALACRITTY_WINDOW_ID");

    private record Rgb(int r, int g, int b, int indexed) {
    }

    /**
     * Picks the theme for a terminal: plain on a dumb terminal or when {@code NO_COLOR} is set (no-color.org),
     * otherwise 24-bit or 256-color as {@link #trueColor} decides.
     *
     * @param terminal the terminal output goes to
     * @param env the environment
     * @return the theme
     */
    static Theme of(Terminal terminal, UnaryOperator<@Nullable String> env) {
        String noColor = env.apply("NO_COLOR");
        String type = terminal.getType();
        boolean dumb = type == null || type.startsWith(Terminal.TYPE_DUMB);
        if (dumb || (noColor != null && !noColor.isEmpty())) {
            return PLAIN;
        }
        return trueColor(type, env) ? TRUE_COLOR : ANSI;
    }

    /**
     * Whether a terminal shows 24-bit color, after Pi's {@code detectCapabilitiesFromEnvironment}: tmux and screen
     * only with an explicit hint, known terminals always, others when {@code COLORTERM} is {@code truecolor} or
     * {@code 24bit} or {@code TERM} ends in {@code -direct}.
     *
     * @param type the terminal type ({@code TERM})
     * @param env the environment
     * @return whether to send 24-bit color
     */
    static boolean trueColor(String type, UnaryOperator<@Nullable String> env) {
        String term = type.toLowerCase(Locale.ROOT);
        String program = lower(env.apply("TERM_PROGRAM"));
        String colorTerm = lower(env.apply("COLORTERM"));
        boolean hint = colorTerm.equals("truecolor") || colorTerm.equals("24bit") || term.endsWith("-direct");
        if (env.apply("TMUX") != null || term.startsWith("tmux")) {
            return hint;
        }
        if (term.startsWith("screen")) {
            return term.endsWith("-direct");
        }
        boolean known = TRUE_COLOR_PROGRAMS.contains(program) || term.contains("ghostty")
                || term.startsWith("alacritty") || lower(env.apply("TERMINAL_EMULATOR")).equals("jetbrains-jediterm")
                || TRUE_COLOR_VARIABLES.stream().anyMatch(name -> env.apply(name) != null);
        return known || hint;
    }

    private static String lower(@Nullable String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    /**
     * Whether this theme sends escapes.
     *
     * @return false for {@link #PLAIN}
     */
    boolean color() {
        return colors != Colors.NONE;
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
        return fg(MUTED, text);
    }

    /** Thinking text, which Pi shows in italic in its own gray. */
    String thinking(String text) {
        return italic(fg(THINKING, text));
    }

    /** List bullets and inline code. */
    String accent(String text) {
        return fg(VIOLET, text);
    }

    String heading(String text) {
        return fg(YELLOW, text);
    }

    String link(String text) {
        return fg(BLUE, text);
    }

    /** Code block lines and added diff lines. */
    String green(String text) {
        return fg(GREEN, text);
    }

    /** Errors and removed diff lines. */
    String error(String text) {
        return fg(RED, text);
    }

    /** Shell commands run with {@code !}. */
    String bash(String text) {
        return fg(MINT, text);
    }

    String warning(String text) {
        return fg(YELLOW, text);
    }

    private String fg(Rgb rgb, String text) {
        String on = colors == Colors.TRUE_COLOR ? "38;2;" + rgb.r() + ";" + rgb.g() + ";" + rgb.b()
                : "38;5;" + rgb.indexed();
        return wrap(on, FG_OFF, text);
    }

    private String wrap(String on, String off, String text) {
        if (!color() || text.isEmpty()) {
            return text;
        }
        // An inner style that turns the same attribute off (bold in a heading, code color in a link) would end
        // this one early; turn it back on after each such reset.
        String start = ESC + on + "m";
        String end = ESC + off + "m";
        return start + text.replace(end, end + start) + end;
    }
}
