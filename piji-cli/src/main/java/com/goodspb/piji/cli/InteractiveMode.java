package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.QueuedMessages;
import com.goodspb.piji.agent.Subscription;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.BashResult;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.coding.resources.SkillInvocation;
import com.goodspb.piji.coding.session.SessionManager;
import com.goodspb.piji.session.CompactionEvent;
import com.goodspb.piji.session.compaction.CompactionException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.jline.keymap.KeyMap;
import org.jline.reader.Binding;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.Reference;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jspecify.annotations.Nullable;

/**
 * The interactive loop, after Pi's {@code InteractiveMode}: the prompt stays at the bottom while runs go on,
 * and their output is printed above it ({@link LineReader#printAbove}), so everything stays in the scrollback.
 *
 * <p>Keys, Pi's defaults: Enter sends a prompt, or steers a run in progress; Alt+Enter queues a follow-up;
 * Alt+Up takes the queued messages back into the editor; Esc does the same and aborts the run; Ctrl+C clears the
 * editor and twice within half a second exits, as do Ctrl+D on an empty editor and {@code /quit}; Shift+Tab
 * cycles the thinking level; Ctrl+P cycles the model and Ctrl+L starts {@code /model}; Ctrl+O and Ctrl+T toggle
 * tool output and thinking. After each run two status lines show the totals, as Pi's footer does.
 *
 * <p>While a run or a compaction is in progress, a {@link WorkingIndicator} spins above the prompt.
 *
 * <p>{@code /compact [instructions]} compacts the context in the background, as Pi does: Esc cancels it, and
 * messages typed meanwhile are sent once it ends.
 *
 * <p>{@code !command} runs a shell command in the background and shows its output; the model sees it on its
 * next request, unless it was typed as {@code !!command}. One runs at a time, and Esc cancels it.
 *
 * <p>{@code /resume}, {@code /fork}, {@code /tree} and {@code /copy} are {@link SessionCommands}; switching to
 * another session prints its history, as Pi re-renders the chat, and so does starting with one.
 */
final class InteractiveMode implements SessionCommands.Host {

    /**
     * What interactive mode needs besides the session and terminal.
     *
     * @param theme the styles
     * @param home the user's home directory, shown as {@code ~}
     * @param models the models whose provider has credentials, for switching
     * @param defaultThinking the settings' default thinking level, applied when the model changes
     * @param sessionDir the working directory's session directory, for {@code /resume}
     * @param clipboard where {@code /copy} copies to
     * @param extensionOutput where extensions' notifications and errors go; redirected to the editor
     */
    record Options(Theme theme, Path home, List<Model> models, @Nullable ThinkingLevel defaultThinking,
            Path sessionDir, Clipboard clipboard, ExtensionOutput extensionOutput) {}

    /** Creates the session for another session manager, with the options of the command line, as Pi does. */
    @FunctionalInterface
    interface SessionFactory {
        /**
         * Creates a session.
         *
         * @param sessions the session manager
         * @return the session
         * @throws CliArgs.UsageException if a command-line option no longer applies
         * @throws ModelSelection.SelectionException if no model can be selected
         */
        AgentSession create(SessionManager sessions) throws CliArgs.UsageException, ModelSelection.SelectionException;
    }

    private static final String PROMPT = "> ";
    private static final String WORKING = "Working (Esc to interrupt)";
    private static final String MODEL_COMMAND = "/model";
    private static final String COMPACT_COMMAND = "/compact";
    private static final long DOUBLE_PRESS_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    /** How long a lone Esc waits for the rest of a key sequence; JLine's default is a full second. */
    private static final long ESCAPE_TIMEOUT_MILLIS = 100;

    private final SessionFactory factory;
    private final Terminal terminal;
    private final Options options;
    private final SessionCommands commands;
    /** The session and its model switcher; replaced by the session commands on the reader's thread. */
    private volatile AgentSession session;
    private volatile ModelSwitcher models;
    private Subscription subscription = () -> { };
    /** Text for the editor at the next prompt. */
    private String draft = "";
    private final PromptReader reader;
    private final EventPrinter printer;
    private final StatusLine status;
    private final WorkingIndicator indicator;
    /** Why a compaction is in progress, or {@code null} if none is. */
    private volatile CompactionEvent.@Nullable Reason compacting;
    private final Object runLock = new Object();
    /** The prompts in progress; replaced under {@code runLock}, read from the reader's key bindings too. */
    private volatile CompletableFuture<Void> run = CompletableFuture.completedFuture(null);
    /** The shell command typed with {@code !} in progress; replaced on the reader's thread. */
    private volatile CompletableFuture<Void> bash = CompletableFuture.completedFuture(null);
    /** The session running {@link #bash}, which may have been switched away from since. */
    private volatile AgentSession bashSession;
    private long lastInterrupt;

    InteractiveMode(AgentSession session, SessionFactory factory, Terminal terminal, Options options) {
        this.session = session;
        this.bashSession = session;
        this.factory = factory;
        this.terminal = terminal;
        this.options = options;
        this.models = new ModelSwitcher(session, options.models(), options.defaultThinking());
        this.reader = new PromptReader(terminal, "piji");
        reader.setCompleter(completer());
        reader.setVariable(LineReader.AMBIGUOUS_BINDING, ESCAPE_TIMEOUT_MILLIS);
        // JLine would expand !! and !text from its history, as bash does; here they are shell commands.
        reader.setOpt(LineReader.Option.DISABLE_EVENT_EXPANSION);
        this.printer = new EventPrinter(options.theme(), this::width, reader::printAbove);
        this.status = new StatusLine(options.theme());
        this.indicator = new WorkingIndicator(options.theme(), this::activity, reader::showAbove);
        this.commands = new SessionCommands(this, options.theme(), options.sessionDir(), options.clipboard(),
                Instant::now);
        bindKeys();
    }

    private Completer completer() {
        return (lineReader, line, candidates) -> {
            if (line.wordIndex() == 0 && line.word().startsWith("/")) {
                Help.names().forEach(command -> candidates.add(new Candidate(command)));
                Help.extensionNames(session.extensionCommands())
                        .forEach(command -> candidates.add(new Candidate(command)));
                Help.promptNames(session.prompts(), session.extensionCommands())
                        .forEach(command -> candidates.add(new Candidate(command)));
                Help.skillNames(session.skills()).forEach(command -> candidates.add(new Candidate(command)));
            } else if (line.wordIndex() == 1 && line.words().getFirst().equals(MODEL_COMMAND)) {
                models.names().forEach(name -> candidates.add(new Candidate(name)));
            }
        };
    }

    /**
     * Runs until the user exits.
     *
     * @param prompts the prompts from the command line, sent one after another before any typed prompt
     * @param images attached to the first prompt
     * @param resume whether to pick a session first, for {@code --resume}
     * @return the exit code
     */
    int run(List<String> prompts, List<ImageContent> images, boolean resume) {
        printHeader();
        options.extensionOutput().redirect(this::notice,
                error -> reader.printAbove(options.theme().error(error.message())));
        // Pi's getBuiltInCommandConflictDiagnostics: the built-in wins.
        Help.shadowed(session.extensionCommands()).forEach(command -> notice("Warning: Extension command /"
                + command.name() + " from " + command.extension() + " conflicts with a built-in command and is "
                + "skipped"));
        subscription = subscribe(session);
        try {
            if (resume && !pickSession()) {
                notice("No session selected");
                return Cli.EXIT_OK;
            }
            if (!resume) {
                showHistory();
            }
            synchronized (runLock) {
                start(prompts, images, true);
            }
            return loop();
        } finally {
            subscription.close();
            terminal.flush();
        }
    }

    /** Pi's session picker for {@code --resume}: the list, then a number or id; nothing typed cancels. */
    private boolean pickSession() {
        while (commands.listSessions()) {
            String answer;
            try {
                answer = reader.readLine("Resume session: ").strip();
            } catch (UserInterruptException | EndOfFileException e) {
                return false;
            }
            if (answer.isEmpty()) {
                return false;
            }
            AgentSession before = session;
            commands.resume(answer);
            if (session != before) {
                return true;
            }
        }
        return false;
    }

    private int loop() {
        while (true) {
            String line;
            try {
                String text = draft;
                draft = "";
                line = reader.readLine(PROMPT, null, text);
            } catch (UserInterruptException e) {
                // Ctrl+C clears the editor; a second one soon after exits, as Pi's handleCtrlC.
                long now = System.nanoTime();
                if (lastInterrupt != 0 && now - lastInterrupt < DOUBLE_PRESS_NANOS) {
                    return exit();
                }
                lastInterrupt = now;
                continue;
            } catch (EndOfFileException e) {
                return exit();
            }
            String text = line.strip();
            if (text.isEmpty()) {
                continue;
            }
            if (text.equals("/quit") || text.equals("/exit")) {
                return exit();
            }
            try {
                if (!bashCommand(text) && !command(text)) {
                    submit(text);
                }
            } catch (RuntimeException e) {
                // As Pi's showError: a failed command is reported and the editor stays usable.
                reader.printAbove(options.theme().error("Error: " + e.getMessage()));
            }
        }
    }

    /**
     * Pi's {@code handleBashCommand}: {@code !command} runs the command on a thread of its own, so the editor stays
     * usable, and {@code !!command} keeps it from the model. Returns whether the text was one; a bare {@code !} is
     * an ordinary message.
     */
    private boolean bashCommand(String text) {
        @Nullable String command = shellCommand(text);
        if (command == null) {
            return false;
        }
        if (!bash.isDone()) {
            notice(options.theme().warning("A bash command is already running. Press Esc to cancel it first."));
            draft(text);
            return true;
        }
        boolean excluded = text.startsWith("!!");
        AgentSession current = session;
        bashSession = current;
        printer.bashStart(command, excluded);
        bash = CompletableFuture.runAsync(() -> {
            try {
                BashResult result = current.executeBash(command, excluded, output -> { });
                printer.bashEnd(new CodingMessage.BashExecution(command, result.output(), result.exitCode(),
                        result.cancelled(), result.truncated(), result.fullOutputPath(), result.fullOutputError(),
                        excluded, Instant.now()));
            } catch (IOException e) {
                notice(options.theme().error("Error: " + e.getMessage()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, task -> Thread.ofVirtual().name("piji-bash").start(task));
        return true;
    }

    /** The command of {@code !command} or {@code !!command}, or {@code null} for other text or a bare bang. */
    private static @Nullable String shellCommand(String text) {
        if (!text.startsWith("!")) {
            return null;
        }
        String command = text.substring(text.startsWith("!!") ? 2 : 1).strip();
        return command.isEmpty() ? null : command;
    }

    /** Runs a slash command other than quitting; returns whether the text was one. */
    private boolean command(String text) {
        if (text.equals(MODEL_COMMAND) || text.startsWith(MODEL_COMMAND + " ")) {
            models.select(text.substring(MODEL_COMMAND.length())).forEach(this::notice);
            return true;
        }
        if (text.equals(COMPACT_COMMAND) || text.startsWith(COMPACT_COMMAND + " ")) {
            compact(text.substring(COMPACT_COMMAND.length()).strip());
            return true;
        }
        if (text.equals("/help")) {
            Help.lines(options.theme(), session.skills(), session.prompts(), session.extensionCommands())
                    .forEach(reader::printAbove);
            return true;
        }
        return commands.handle(text);
    }

    /** A typed prompt: starts a run, or steers the one in progress if Enter's binding did not already. */
    private void submit(String text) {
        if (session.isExtensionCommand(text)) {
            command(session, text);
            return;
        }
        synchronized (runLock) {
            if (running()) {
                queue(text, true);
            } else {
                start(List.of(text), List.of(), false);
            }
        }
    }

    /**
     * Runs an extension command at once, even while a run is in progress, as Pi does. When idle, a run the command
     * starts counts as in progress and ends with the status lines, like a typed prompt's.
     */
    private void command(AgentSession current, String text) {
        synchronized (runLock) {
            if (running()) {
                current.prompt(text);
                return;
            }
            int before = current.state().messages().size();
            run = current.prompt(text).thenRun(() -> {
                if (current.state().messages().size() != before) {
                    printStatus();
                }
            });
            indicator.wake();
        }
    }

    /**
     * Runs prompts one after another; the run counts as in progress until the last one ends. Each prompt ends
     * with the status lines, and an error is shown before them.
     */
    private void start(List<String> prompts, List<ImageContent> images, boolean show) {
        run = prompts(prompts, images, show);
        indicator.wake();
    }

    private CompletableFuture<Void> prompts(List<String> prompts, List<ImageContent> images, boolean show) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int i = 0; i < prompts.size(); i++) {
            String prompt = prompts.get(i);
            List<ImageContent> attached = i == 0 ? images : List.of();
            chain = chain.thenCompose(ignored -> {
                if (show) {
                    // Shown as if typed at the prompt, so the transcript reads the same.
                    reader.printAbove(PROMPT + prompt);
                }
                return session.prompt(prompt, attached).handle((done, error) -> {
                    if (error != null) {
                        Throwable cause = error instanceof CompletionException && error.getCause() != null
                                ? error.getCause() : error;
                        notice("Error: " + cause.getMessage());
                    }
                    printStatus();
                    return null;
                });
            });
        }
        return chain;
    }

    /**
     * Pi's {@code handleCompactCommand}: the run in progress is stopped, then the compaction runs like a prompt, so
     * Esc cancels it. Failures are shown by the compaction's end event. Messages typed meanwhile were queued;
     * they are sent afterwards, as Pi's {@code flushCompactionQueue}.
     */
    private void compact(String instructions) {
        stopRun();
        AgentSession current = session;
        synchronized (runLock) {
            run = CompletableFuture.runAsync(() -> {
                try {
                    current.compact(instructions.isEmpty() ? null : instructions);
                } catch (CompactionException e) {
                    // Shown by the end event.
                } catch (RuntimeException e) {
                    notice(options.theme().error("Error: " + e.getMessage()));
                }
            }, task -> Thread.ofVirtual().name("piji-compact").start(task)).thenCompose(ignored -> {
                reader.printAbove("");
                printStatus();
                QueuedMessages queued = current.clearQueue();
                var texts = new ArrayList<String>();
                for (List<AgentMessage> list : List.of(queued.steering(), queued.followUps())) {
                    list.stream().map(InteractiveMode::text).filter(t -> !t.isBlank()).forEach(texts::add);
                }
                return prompts(texts, List.of(), true);
            });
            indicator.wake();
        }
    }

    private Subscription subscribe(AgentSession target) {
        compacting = null;
        Subscription events = target.subscribe(event -> {
            printer.accept(event);
            if (event instanceof AgentEvent.AgentStart) {
                // Also for a run an extension started.
                indicator.wake();
            }
        });
        Subscription compactions = target.subscribeCompaction(this::compaction);
        return () -> {
            events.close();
            compactions.close();
        };
    }

    /** The indicator shows that a compaction runs; a terminal that cannot redraw gets a printed line instead. */
    private void compaction(CompactionEvent event) {
        boolean start = event instanceof CompactionEvent.Start;
        compacting = start ? event.reason() : null;
        if (!start || !reader.canShowAbove()) {
            printer.accept(event);
        }
        indicator.wake();
    }

    /** What the indicator says, or {@code null} when nothing is in progress. */
    private @Nullable String activity() {
        CompactionEvent.Reason reason = compacting;
        if (reason != null) {
            return EventPrinter.compacting(reason);
        }
        return running() ? WORKING : null;
    }

    /** Whether a prompt is in progress, or a run an extension started, say from an event handler. */
    private boolean running() {
        return !run.isDone() || session.state().isStreaming();
    }

    private int exit() {
        if (!bash.isDone()) {
            bashSession.abortBash();
            bash.join();
        }
        if (running()) {
            session.abort();
            session.waitForIdle();
        }
        return Cli.EXIT_OK;
    }

    private void bindKeys() {
        KeyMap<Binding> keys = reader.getKeyMaps().get(LineReader.MAIN);
        // JLine binds Ctrl+C to interrupt only in its emacs and vi keymaps; a dumb terminal's keymap would
        // insert it as text.
        keys.bind(new Reference(LineReader.INTERRUPT), KeyMap.ctrl('C'));
        bind(keys, "piji-submit", this::enter, "\r", "\n");
        bind(keys, "piji-follow-up", this::followUp, KeyMap.alt('\r'), KeyMap.alt('\n'));
        bind(keys, "piji-dequeue", () -> restoreQueue(false), "\u001b[1;3A", "\u001b\u001b[A");
        bind(keys, "piji-escape", this::escape, KeyMap.esc());
        bind(keys, "piji-cycle-thinking", this::cycleThinking, "\u001b[Z");
        bind(keys, "piji-cycle-model", () -> notice(models.cycle()), KeyMap.ctrl('P'));
        bind(keys, "piji-select-model", this::selectModel, KeyMap.ctrl('L'));
        bind(keys, "piji-toggle-tools", printer::toggleTools, KeyMap.ctrl('O'));
        bind(keys, "piji-toggle-thinking", printer::toggleThinking, KeyMap.ctrl('T'));
    }

    private void bind(KeyMap<Binding> keys, String name, Runnable action, String... sequences) {
        reader.getWidgets().put(name, () -> {
            action.run();
            return true;
        });
        for (String sequence : sequences) {
            keys.bind(new Reference(name), sequence);
        }
    }

    /**
     * Enter: while a run is in progress a plain message steers it, as Pi's submit handler; else submit. Slash
     * commands and shell commands are submitted, never sent to the model as steering.
     */
    private void enter() {
        String text = reader.getBuffer().toString().strip();
        synchronized (runLock) {
            if (running() && !text.isEmpty() && !text.startsWith("/") && shellCommand(text) == null) {
                takeInput(text);
                queue(text, true);
                return;
            }
        }
        reader.callWidget(LineReader.ACCEPT_LINE);
    }

    /** Alt+Enter: queues a follow-up while a run is in progress, else acts like Enter, as Pi's handleFollowUp. */
    private void followUp() {
        String text = reader.getBuffer().toString().strip();
        synchronized (runLock) {
            if (running() && !text.isEmpty()) {
                takeInput(text);
                queue(text, false);
                return;
            }
        }
        reader.callWidget(LineReader.ACCEPT_LINE);
    }

    /** Steers the run in progress or queues a follow-up; a skill command whose file is unreadable is not sent. */
    private void queue(String text, boolean steer) {
        try {
            if (steer) {
                session.steer(text);
            } else {
                session.followUp(text);
            }
            notice((steer ? "Steering: " : "Follow-up: ") + text);
        } catch (UncheckedIOException | IllegalArgumentException e) {
            notice("Error: " + e.getMessage());
        }
    }

    /** Moves the typed text into the history and clears the editor. */
    private void takeInput(String text) {
        reader.getHistory().add(text);
        reader.getBuffer().clear();
    }

    /**
     * Alt+Up and Esc: put the queued messages back in the editor above what is typed, as Pi's
     * {@code restoreQueuedMessagesToEditor}; Esc also aborts the run in progress and does nothing otherwise.
     */
    private void restoreQueue(boolean abort) {
        if (abort && !running()) {
            return;
        }
        QueuedMessages queued = session.clearQueue();
        var texts = new ArrayList<String>();
        for (List<AgentMessage> list : List.of(queued.steering(), queued.followUps())) {
            list.stream().map(InteractiveMode::text).filter(t -> !t.isBlank()).forEach(texts::add);
        }
        if (!texts.isEmpty()) {
            String typed = reader.getBuffer().toString();
            if (!typed.isBlank()) {
                texts.add(typed);
            }
            reader.getBuffer().clear();
            reader.getBuffer().write(String.join("\n\n", texts));
        }
        if (abort) {
            session.abort();
        } else {
            int count = queued.steering().size() + queued.followUps().size();
            notice(count == 0 ? "No queued messages to restore"
                    : "Restored " + count + " queued message" + (count > 1 ? "s" : "") + " to editor");
        }
    }

    /** Esc, as Pi's: aborts the run in progress, else cancels the shell command in progress. */
    private void escape() {
        if (running()) {
            restoreQueue(true);
        } else if (!bash.isDone()) {
            bashSession.abortBash();
        }
    }

    /** Shift+Tab, as Pi's cycleThinkingLevel. */
    private void cycleThinking() {
        notice(session.cycleThinkingLevel()
                .map(level -> "Thinking level: " + level.name().toLowerCase(Locale.ROOT))
                .orElse("Current model does not support thinking"));
    }

    /** Ctrl+L: Pi opens its model selector; here it starts {@code /model} for Tab to complete. */
    private void selectModel() {
        reader.getBuffer().clear();
        reader.getBuffer().write(MODEL_COMMAND + " ");
    }

    @Override
    public AgentSession session() {
        return session;
    }

    @Override
    public void stopRun() {
        if (!running()) {
            return;
        }
        restoreQueue(true);
        String queued = reader.getBuffer().toString();
        reader.getBuffer().clear();
        session.waitForIdle();
        run.handle((done, error) -> null).join();
        draft(queued);
    }

    @Override
    public boolean switchTo(SessionManager sessions) {
        stopRun();
        AgentSession next;
        try {
            next = factory.create(sessions);
        } catch (CliArgs.UsageException | ModelSelection.SelectionException | RuntimeException e) {
            notice(options.theme().error("Error: " + e.getMessage()));
            return false;
        }
        subscription.close();
        session = next;
        models = new ModelSwitcher(next, options.models(), options.defaultThinking());
        subscription = subscribe(next);
        Path file = next.sessionManager().sessionFile();
        reader.printAbove("");
        notice("session " + (file == null ? "(not saved)" : file));
        showHistory();
        return true;
    }

    @Override
    public void showHistory() {
        List<AgentMessage> messages = session.state().messages();
        boolean conversation = messages.stream().anyMatch(m -> m instanceof LlmMessage(UserMessage u));
        if (conversation) {
            printer.replay(messages);
            printStatus();
        }
    }

    @Override
    public void draft(String text) {
        if (draft.isBlank() && !text.isBlank()) {
            draft = text;
        }
    }

    @Override
    public void print(String line) {
        reader.printAbove(line);
    }

    @Override
    public int width() {
        return terminal.getSize().getColumns();
    }

    private void printStatus() {
        Path cwd = Path.of(session.sessionManager().cwd());
        var snapshot = new StatusLine.Snapshot(cwd, options.home(), GitBranch.of(cwd).orElse(null),
                session.state().model(), session.state().thinking(),
                options.models().stream().map(Model::provider).distinct().count() > 1,
                session.sessionManager().entries(), session.sessionManager().branchPath());
        status.render(snapshot, width()).forEach(reader::printAbove);
    }

    private void printHeader() {
        Model model = session.state().model();
        Path file = session.sessionManager().sessionFile();
        Theme theme = options.theme();
        reader.printAbove("piji " + Cli.version());
        reader.printAbove("model " + model.provider() + "/" + model.id() + " · thinking "
                + session.state().thinking().name().toLowerCase(Locale.ROOT));
        reader.printAbove("session " + (file == null ? "(not saved)" : file));
        // Two lines of keys that fit 80 columns.
        reader.printAbove(theme.muted(
                "Esc abort · Enter steer · Alt+Enter follow-up · Alt+Up unqueue · Ctrl+C×2 exit"));
        reader.printAbove(theme.muted("Shift+Tab thinking · Ctrl+P/L model · Ctrl+O tools · Ctrl+T thinking · /help"));
        reader.printAbove("");
    }

    private void notice(String line) {
        reader.printAbove(options.theme().muted(line));
    }

    /** A queued message's text; an expanded skill command goes back to the command that was typed. */
    private static String text(AgentMessage message) {
        String text = message instanceof LlmMessage(UserMessage user)
                ? user.content().stream().filter(TextContent.class::isInstance)
                        .map(c -> ((TextContent) c).text()).collect(Collectors.joining("\n"))
                : "";
        return SkillInvocation.parse(text)
                .map(skill -> SkillInvocation.COMMAND_PREFIX + skill.name()
                        + (skill.userMessage() == null ? "" : " " + skill.userMessage()))
                .orElse(text);
    }
}
