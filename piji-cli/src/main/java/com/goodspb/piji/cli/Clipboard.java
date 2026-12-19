package com.goodspb.piji.cli;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;

/**
 * Copies text to the system clipboard, a port of Pi's {@code copyToClipboard} without its native addon and
 * WSL route: the platform's clipboard command first ({@code pbcopy}, {@code clip}, {@code termux-clipboard-set},
 * {@code wl-copy}, {@code xclip}, {@code xsel}), then the terminal's OSC 52 sequence for remote sessions, or
 * when a Linux session has no display and no command worked.
 */
final class Clipboard {

    /** Pi's limit for the base64 text in one OSC 52 sequence. */
    static final int MAX_OSC52_ENCODED_LENGTH = 100_000;
    private static final long TIMEOUT_SECONDS = 5;

    /** Runs a clipboard command. */
    @FunctionalInterface
    interface Runner {
        /**
         * Runs a command with the text on its standard input.
         *
         * @param command the command and its arguments
         * @param input the text to write
         * @return whether the command ran and exited with status 0
         */
        boolean run(List<String> command, String input);
    }

    /** Thrown when no route copied the text; the message says what to install where Pi does. */
    static final class ClipboardException extends Exception {
        private static final long serialVersionUID = 1L;

        ClipboardException(String message) {
            super(message);
        }
    }

    private final String os;
    private final UnaryOperator<@Nullable String> env;
    private final Runner runner;
    private final Consumer<String> terminal;

    /**
     * Creates a clipboard.
     *
     * @param os the operating system name, as the {@code os.name} property gives it
     * @param env reads environment variables
     * @param runner runs clipboard commands
     * @param terminal writes a control sequence to the terminal
     */
    Clipboard(String os, UnaryOperator<@Nullable String> env, Runner runner, Consumer<String> terminal) {
        this.os = os.toLowerCase(Locale.ROOT);
        this.env = env;
        this.runner = runner;
        this.terminal = terminal;
    }

    /**
     * Copies text.
     *
     * @param text the text
     * @throws ClipboardException if no route copied it
     */
    void copy(String text) throws ClipboardException {
        boolean copied = false;
        for (List<String> command : commands()) {
            if (runner.run(command, text)) {
                copied = true;
                break;
            }
        }
        // OSC 52 cannot be verified, so a desktop session reports the failure instead; without a display the
        // terminal is the only route, and remote sessions always send it to reach the client's clipboard.
        boolean headless = linux() && !set("DISPLAY") && !set("WAYLAND_DISPLAY") && !set("TERMUX_VERSION");
        boolean oversized = false;
        if (remote() || (!copied && headless)) {
            String encoded = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
            if (encoded.length() > MAX_OSC52_ENCODED_LENGTH) {
                oversized = true;
            } else {
                terminal.accept("\u001b]52;c;" + encoded + "\u0007");
                copied = true;
            }
        }
        if (copied) {
            return;
        }
        throw new ClipboardException(failure(oversized));
    }

    private List<List<String>> commands() {
        var commands = new ArrayList<List<String>>();
        if (os.startsWith("mac")) {
            commands.add(List.of("pbcopy"));
        } else if (os.startsWith("windows")) {
            commands.add(List.of("clip"));
        } else {
            if (set("TERMUX_VERSION")) {
                commands.add(List.of("termux-clipboard-set"));
            }
            if (set("WAYLAND_DISPLAY")) {
                commands.add(List.of("wl-copy", "-t", "text/plain"));
            }
            if (set("DISPLAY")) {
                commands.add(List.of("xclip", "-selection", "clipboard"));
                commands.add(List.of("xsel", "--clipboard", "--input"));
            }
        }
        return commands;
    }

    private String failure(boolean oversized) {
        if (oversized) {
            return "Clipboard unavailable: text exceeds the OSC 52 size limit";
        }
        if (set("TERMUX_VERSION")) {
            return "Clipboard unavailable: install the Termux:API app and `termux-api` package";
        }
        if (linux() && set("WAYLAND_DISPLAY")) {
            return "Clipboard unavailable: install `wl-clipboard` (`wl-copy`) or check Wayland access";
        }
        if (linux() && set("DISPLAY")) {
            return "Clipboard unavailable: install `xclip` or `xsel`, or check X11 access";
        }
        return "Clipboard unavailable";
    }

    /** Pi's {@code isRemoteSession}, with {@code PIJI_CLIPBOARD_OSC52=1} for Pi's {@code PI_CLIPBOARD_OSC52}. */
    private boolean remote() {
        return set("SSH_CONNECTION") || set("SSH_CLIENT") || set("MOSH_CONNECTION")
                || "1".equals(env.apply("PIJI_CLIPBOARD_OSC52"));
    }

    private boolean linux() {
        return os.startsWith("linux");
    }

    private boolean set(String name) {
        String value = env.apply(name);
        return value != null && !value.isEmpty();
    }

    /**
     * Runs a command as a process, giving up after five seconds as Pi does.
     *
     * @param command the command and its arguments
     * @param input the text for its standard input
     * @return whether it exited with status 0; {@code false} if it could not start
     */
    static boolean runProcess(List<String> command, String input) {
        Process process;
        try {
            process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException e) {
            return false;
        }
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(input.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            process.destroyForcibly();
            return false;
        }
        try {
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return false;
        }
    }
}
