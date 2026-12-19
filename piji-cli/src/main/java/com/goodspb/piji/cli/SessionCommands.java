package com.goodspb.piji.cli;

import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.coding.session.SessionException;
import com.goodspb.piji.coding.session.SessionInfo;
import com.goodspb.piji.coding.session.SessionManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * The commands of interactive mode that act on the session, after Pi's: {@code /resume}, {@code /new},
 * {@code /fork}, {@code /tree}, {@code /copy}, {@code /session} and {@code /thinking}. Where Pi opens a selector, the command without an argument prints a numbered list and the
 * same command with a number or id acts on it, as {@code /model} does.
 */
final class SessionCommands {

    /** What the commands need from interactive mode. */
    interface Host {
        /**
         * Returns the current session.
         *
         * @return the session
         */
        AgentSession session();

        /** Aborts the run in progress, if any, waits for it to end and puts queued messages in the editor. */
        void stopRun();

        /**
         * Replaces the session with one over another session manager and prints its history.
         *
         * @param sessions the session manager
         * @return whether it worked; a failure was shown and the current session stays
         */
        boolean switchTo(SessionManager sessions);

        /** Prints the current session's history and status again, after the branch changed. */
        void showHistory();

        /**
         * Puts text in the editor for the next prompt, if the editor is empty.
         *
         * @param text the text
         */
        void draft(String text);

        /**
         * Prints a line above the prompt.
         *
         * @param line the line, styled
         */
        void print(String line);

        /**
         * Returns the terminal width.
         *
         * @return the width in columns
         */
        int width();
    }

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final Host host;
    private final Theme theme;
    private final Path sessionDir;
    private final Clipboard clipboard;
    private final Supplier<Instant> clock;

    /**
     * Creates the commands.
     *
     * @param host interactive mode
     * @param theme the styles
     * @param sessionDir the working directory's session directory, listed by {@code /resume}
     * @param clipboard where {@code /copy} copies to
     * @param clock the current time, for the ages {@code /resume} shows
     */
    SessionCommands(Host host, Theme theme, Path sessionDir, Clipboard clipboard, Supplier<Instant> clock) {
        this.host = host;
        this.theme = theme;
        this.sessionDir = sessionDir;
        this.clipboard = clipboard;
        this.clock = clock;
    }

    /**
     * Runs a command if the text is one of these.
     *
     * @param text the typed line, stripped
     * @return whether it was one of these commands
     */
    boolean handle(String text) {
        String[] parts = text.split("\\s+", 2);
        String argument = parts.length > 1 ? parts[1].strip() : "";
        switch (parts[0]) {
            case "/resume" -> resume(argument);
            case "/new" -> newSession(argument);
            case "/session" -> showSession(argument);
            case "/thinking" -> thinking(argument);
            case "/fork" -> fork(argument);
            case "/tree" -> tree(argument);
            case "/copy" -> copy();
            default -> {
                return false;
            }
        }
        return true;
    }

    /**
     * Prints the sessions {@code /resume} can open, most recent first.
     *
     * @return whether there are any
     */
    boolean listSessions() {
        List<SessionInfo> sessions = SessionManager.list(sessionDir);
        if (sessions.isEmpty()) {
            notice("No sessions found");
            return false;
        }
        Path current = host.session().sessionManager().sessionFile();
        Instant now = clock.get();
        for (int i = 0; i < sessions.size(); i++) {
            SessionInfo info = sessions.get(i);
            String marker = info.path().equals(current) ? "→ " : "  ";
            String head = marker + (i + 1) + ". " + age(info.modified(), now) + " · " + info.messageCount()
                    + " message" + (info.messageCount() == 1 ? "" : "s") + " · ";
            String first = SessionTree.normalize(info.firstMessage());
            host.print(theme.muted(head) + SessionTree.cut(first.isEmpty() ? "(no messages)" : first,
                    host.width() - 1 - head.length()));
        }
        notice("Type /resume <number|id> to switch.");
        return true;
    }

    /**
     * Pi's {@code /resume}: opens a session by its number in the list, its id or id prefix, or its path.
     *
     * @param argument what was typed after the command; empty to list the sessions
     */
    void resume(String argument) {
        if (argument.isEmpty()) {
            listSessions();
            return;
        }
        SessionManager current = host.session().sessionManager();
        Path cwd = Path.of(current.cwd());
        SessionManager next;
        try {
            Path file = sessionPath(argument, cwd);
            if (file.equals(current.sessionFile())) {
                notice("Already in this session");
                return;
            }
            host.stopRun();
            next = SessionManager.open(file, cwd, sessionDir);
        } catch (SessionException e) {
            error(e.getMessage());
            return;
        }
        if (host.switchTo(next)) {
            notice("Resumed session");
        }
    }

    /** Pi's {@code /new}: an empty session in the same directory, or in memory if this one is. */
    private void newSession(String argument) {
        if (!argument.isEmpty()) {
            error("Usage: /new");
            return;
        }
        SessionManager current = host.session().sessionManager();
        Path cwd = Path.of(current.cwd());
        host.stopRun();
        SessionManager next = current.isPersisted() ? SessionManager.create(cwd, sessionDir)
                : SessionManager.inMemory(cwd);
        if (host.switchTo(next)) {
            host.print(theme.accent("✓ New session started"));
        }
    }

    /** Pi's {@code /session}: the file, id, message counts, tokens and cost. */
    private void showSession(String argument) {
        if (!argument.isEmpty()) {
            error("Usage: /session");
            return;
        }
        SessionManager sessions = host.session().sessionManager();
        SessionStats.of(sessions.entries()).lines(sessions.sessionFile(), sessions.sessionId(), theme)
                .forEach(host::print);
    }

    /**
     * Pi's {@code /thinking}: sets a level the model supports, named case-insensitively. Without an argument,
     * where Pi opens a selector, lists the levels with the current one marked.
     */
    private void thinking(String argument) {
        AgentSession session = host.session();
        List<ThinkingLevel> levels = session.thinkingLevels();
        if (argument.isEmpty()) {
            ThinkingLevel current = session.state().thinking();
            for (ThinkingLevel level : levels) {
                host.print(theme.muted((level == current ? "→ " : "  ") + name(level)));
            }
            notice("Type /thinking <level> to set it.");
            return;
        }
        var level = levels.stream().filter(l -> name(l).equals(argument.toLowerCase(Locale.ROOT))).findFirst();
        if (level.isEmpty()) {
            error("Unknown thinking level \"" + argument + "\". Available levels: "
                    + String.join(", ", levels.stream().map(SessionCommands::name).toList()) + ".");
            return;
        }
        notice("Thinking level: " + name(session.setThinkingLevel(level.get())));
    }

    private static String name(ThinkingLevel level) {
        return level.name().toLowerCase(Locale.ROOT);
    }

    private Path sessionPath(String argument, Path cwd) {
        if (argument.chars().allMatch(Character::isDigit)) {
            List<SessionInfo> sessions = SessionManager.list(sessionDir);
            int number = parse(argument);
            if (number < 1 || number > sessions.size()) {
                throw new SessionException("No session " + argument + "; type /resume to list them");
            }
            return sessions.get(number - 1).path();
        }
        return SessionSelection.resolve(argument, cwd, sessionDir);
    }

    /**
     * Pi's {@code /fork}: a new session holding the conversation before a user message, which goes back into
     * the editor; before the first message, a new empty session that names this one as its parent.
     */
    private void fork(String argument) {
        var messages = host.session().userMessagesForForking();
        if (messages.isEmpty()) {
            notice("No messages to fork from");
            return;
        }
        if (argument.isEmpty()) {
            for (int i = 0; i < messages.size(); i++) {
                String head = "  " + (i + 1) + ". ";
                host.print(theme.muted(head) + SessionTree.cut(SessionTree.normalize(messages.get(i).text()),
                        host.width() - 1 - head.length()));
            }
            notice("Type /fork <number> to fork before that message.");
            return;
        }
        int number = parse(argument);
        if (number < 1 || number > messages.size()) {
            error("No message " + argument + "; type /fork to list them");
            return;
        }
        AgentSession.ForkMessage selected = messages.get(number - 1);
        SessionManager next;
        try {
            next = forked(selected.entryId());
        } catch (SessionException e) {
            error(e.getMessage());
            return;
        }
        if (host.switchTo(next)) {
            host.draft(selected.text());
            notice("Forked to new session");
        }
    }

    /** Pi's {@code AgentSessionRuntime.fork} with the position before the message. */
    private SessionManager forked(String entryId) {
        SessionManager current = host.session().sessionManager();
        @Nullable String target = current.entry(entryId).map(SessionEntry::parentId).orElse(null);
        Path file = current.sessionFile();
        Path cwd = Path.of(current.cwd());
        if (current.isPersisted() && file != null) {
            if (target != null && !Files.exists(file)) {
                throw new SessionException(
                        "This session has not been saved yet. Send a message before cloning or forking it.");
            }
            host.stopRun();
            SessionManager next;
            if (target == null) {
                next = SessionManager.create(cwd, sessionDir);
                next.newSession(file.toString());
            } else {
                next = SessionManager.open(file, cwd, sessionDir);
                next.fork(target);
            }
            return next;
        }
        host.stopRun();
        if (target == null) {
            current.newSession(null);
        } else {
            current.fork(target);
        }
        return current;
    }

    /**
     * Pi's {@code /tree} without a branch summary: prints the tree, or continues from an entry, which for a
     * user message means from just before it with its text in the editor.
     */
    private void tree(String argument) {
        AgentSession session = host.session();
        SessionManager sessions = session.sessionManager();
        if (argument.isEmpty()) {
            List<String> lines = SessionTree.render(sessions.tree(), sessions.branchPath(), theme, host.width());
            if (lines.isEmpty()) {
                notice("No entries in session");
                return;
            }
            lines.forEach(host::print);
            notice("Type /tree <id> to continue from an entry.");
            return;
        }
        List<SessionEntry> matches = sessions.entries().stream().filter(e -> e.id().equals(argument)).toList();
        if (matches.isEmpty()) {
            matches = sessions.entries().stream().filter(e -> e.id().startsWith(argument)).toList();
        }
        if (matches.size() != 1) {
            error((matches.isEmpty() ? "No entry matches '" : "Several entries match '") + argument + "'");
            return;
        }
        SessionEntry entry = matches.getFirst();
        // Pi checks this before aborting a run: the leaf stays the leaf.
        if (entry.id().equals(sessions.leafId()) && !movesToParent(entry)) {
            notice("Already at this point");
            return;
        }
        host.stopRun();
        AgentSession.TreeNavigation navigation = session.navigateTree(entry.id());
        host.showHistory();
        if (navigation.editorText() != null) {
            host.draft(navigation.editorText());
        }
        notice("Navigated to selected point");
    }

    private static boolean movesToParent(SessionEntry entry) {
        return entry instanceof SessionEntry.CustomMessageEntry
                || entry instanceof SessionEntry.MessageEntry(var id, var parent, var time,
                        LlmMessage(UserMessage user));
    }

    /** Pi's {@code /copy}: the text of the last assistant reply. */
    private void copy() {
        var text = host.session().lastAssistantText();
        if (text.isEmpty()) {
            error("No agent messages to copy yet.");
            return;
        }
        try {
            clipboard.copy(text.get());
            notice("Copied last agent message to clipboard");
        } catch (Clipboard.ClipboardException e) {
            error(Objects.requireNonNullElse(e.getMessage(), "Clipboard unavailable"));
        }
    }

    /** A short age: {@code just now}, minutes, hours or days ago, then the date. */
    static String age(Instant then, Instant now) {
        Duration elapsed = Duration.between(then, now);
        if (elapsed.toMinutes() < 1) {
            return "just now";
        }
        if (elapsed.toHours() < 1) {
            return elapsed.toMinutes() + "m ago";
        }
        if (elapsed.toDays() < 1) {
            return elapsed.toHours() + "h ago";
        }
        if (elapsed.toDays() < 7) {
            return elapsed.toDays() + "d ago";
        }
        return DATE.format(then.atZone(ZoneId.systemDefault()));
    }

    private static int parse(String number) {
        try {
            return Integer.parseInt(number);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void notice(String line) {
        host.print(theme.muted(line));
    }

    private void error(String line) {
        host.print(theme.error(line));
    }
}
