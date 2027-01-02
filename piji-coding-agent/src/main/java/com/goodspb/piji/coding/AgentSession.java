package com.goodspb.piji.coding;

import com.goodspb.piji.agent.Agent;
import com.goodspb.piji.agent.AgentContext;
import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.agent.AgentState;
import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.PrepareNextTurn;
import com.goodspb.piji.agent.QueuedMessages;
import com.goodspb.piji.agent.Subscription;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.compaction.Compactor;
import com.goodspb.piji.coding.extension.ExtensionCommand;
import com.goodspb.piji.coding.internal.BashExecutor;
import com.goodspb.piji.coding.internal.Extensions;
import com.goodspb.piji.coding.resources.Prompt;
import com.goodspb.piji.coding.resources.Prompts;
import com.goodspb.piji.coding.resources.Skill;
import com.goodspb.piji.coding.resources.SkillInvocation;
import com.goodspb.piji.coding.session.SessionContext;
import com.goodspb.piji.coding.session.SessionContext.ModelRef;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.coding.session.SessionManager;
import com.goodspb.piji.coding.tools.BashTool;
import com.goodspb.piji.session.SessionMessage;
import com.goodspb.piji.session.compaction.CompactionException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * A coding agent session: an {@link Agent} with the coding tools and the structured system prompt, recorded in
 * a {@link SessionManager}.
 *
 * <p>A new transcript starts with one system message holding every prompt section and the tool declarations.
 * Before each prompt the session rebuilds the sections for the current model and, when any changed, sends a
 * system message with only the changes ahead of the user message; earlier messages are never rewritten.
 *
 * <p>Every message the agent finishes is appended to the session manager, and so are model and thinking level
 * changes, as Pi does. A session manager that already holds messages is continued from its current branch;
 * the next prompt then patches whatever prompt sections differ from the recorded ones.
 *
 * <p>The context is compacted as Pi does: before a prompt and between turns when it has grown past the model's
 * window minus {@code reserveTokens}, after a run whose response overflowed it (retrying the turn once), and on
 * {@link #compact}. A prompt's future completes only after that recovery, so a UI can treat it as one run.
 */
public final class AgentSession {

    private static final String BUSY = "Agent is already processing a prompt. Use steer() or followUp() to queue "
            + "messages, or wait for completion.";

    private final Agent agent;
    private final SystemPrompt prompt;
    private final SessionManager sessions;
    private final SessionCompactor compactor;
    private final List<Prompt> prompts;
    private final Path cwd;
    private final Extensions extensions;
    private final Set<CancellationToken> bashRuns = ConcurrentHashMap.newKeySet();
    /** Bash executions that ended during an operation, recorded when it ends. Guarded by {@code this}. */
    private final List<CodingMessage.BashExecution> pendingBash = new ArrayList<>();
    private @Nullable CompletableFuture<?> operation;
    /** Whether an operation runs; cleared together with flushing {@link #pendingBash}. Guarded by {@code this}. */
    private boolean operationActive;
    private boolean abortRequested;
    private volatile @Nullable AssistantMessage lastAssistant;

    private AgentSession(AgentOptions agentOptions, SystemPrompt prompt, SessionOptions options,
            Extensions extensions) {
        PrepareNextTurn next = agentOptions.prepareNextTurn();
        AgentOptions withCompaction = agentOptions.toBuilder().prepareNextTurn(turn -> prepareNextTurn(turn, next))
                .build();
        this.agent = new Agent(withCompaction);
        this.prompt = prompt;
        this.sessions = options.sessionManager();
        this.prompts = options.prompts();
        this.cwd = agentOptions.cwd();
        this.extensions = extensions;
        this.compactor = new SessionCompactor(agent, withCompaction, sessions, options.compaction());
    }

    /**
     * Creates an idle session. The options' extensions are registered first, in order, so their tools are part
     * of the system prompt.
     *
     * @param options how the session runs
     * @return the session
     */
    public static AgentSession create(SessionOptions options) {
        AgentOptions given = options.agent();
        var extensions = Extensions.load(options.extensions(), given.tools(), options.extensionErrors());
        var agentOptions = given.toBuilder().systemPrompt(null).tools(extensions.tools())
                .beforeToolCall(extensions.beforeToolCall(given.beforeToolCall()))
                .afterToolCall(extensions.afterToolCall(given.afterToolCall()))
                .build();
        var prompt = SystemPrompt.of(agentOptions.cwd())
                .withTools(agentOptions.tools())
                .withCustomPrompt(options.customPrompt())
                .withAppendSystemPrompt(options.appendSystemPrompt())
                .withContextFiles(options.contextFiles())
                .withSkills(options.skills());
        var session = new AgentSession(agentOptions, prompt, options, extensions);
        Agent agent = session.agent;
        SessionManager sessions = options.sessionManager();
        SessionContext restored = sessions.buildContext();
        Model model = agentOptions.model();
        // As Pi's createAgentSession, a level the model cannot use is clamped, so off without reasoning.
        ThinkingLevel thinking = model.clampThinking(agentOptions.thinking());
        if (thinking != agentOptions.thinking()) {
            agent.setThinkingLevel(thinking);
        }
        if (restored.messages().isEmpty()) {
            var definitions = agentOptions.tools().stream().map(AgentTool::definition).toList();
            // A fixed timestamp, as in Agent, so the same options always give the same transcript.
            var head = AgentMessage.of(new SystemMessage("", prompt.withModel(model).sections(), definitions,
                    List.of(), Instant.EPOCH));
            agent.replaceMessages(List.of(head));
            // Recorded first so a resumed session can restore them, as Pi's createAgentSession does.
            sessions.appendModelChange(model.provider(), model.id());
            sessions.appendThinkingLevelChange(thinking);
            sessions.appendMessage(head);
        } else {
            agent.replaceMessages(restored.messages());
            if (!new ModelRef(model.provider(), model.id()).equals(restored.model())) {
                sessions.appendModelChange(model.provider(), model.id());
            }
            boolean thinkingRecorded = sessions.branchPath().stream()
                    .anyMatch(SessionEntry.ThinkingLevelChangeEntry.class::isInstance);
            if (!thinkingRecorded || restored.thinkingLevel() != thinking) {
                sessions.appendThinkingLevelChange(thinking);
            }
        }
        agent.subscribe(session::persist);
        extensions.bind(new SessionExtensionContext(session, agentOptions.cwd(), options.extensionErrors(),
                options.notifications()));
        agent.subscribe(extensions::onEvent);
        return session;
    }

    /**
     * Starts a run with a user message.
     *
     * @param text the message text
     * @return completes when the run ends; failed if a run is already active
     */
    public CompletableFuture<Void> prompt(String text) {
        return prompt(text, List.of());
    }

    /**
     * Starts a run with a user message holding text and images. An extension's {@code /name [args]} command
     * runs instead, on the calling thread and even while a run is active, as Pi's {@code prompt}; the images
     * are then ignored. Other commands are expanded first: a {@code /skill:name [request]} command as described
     * on {@link SkillInvocation#expand}, then a {@code /name [args]} prompt as described on
     * {@link Prompts#expand}.
     *
     * @param text the message text
     * @param images images to attach after the text
     * @return completes when the run ends; after an extension command, when the run the command started ends, or
     *     at once if it started none; failed if a run is already active, or if a skill command's file cannot be
     *     read
     */
    public CompletableFuture<Void> prompt(String text, List<ImageContent> images) {
        Optional<String[]> command = extensionCommand(text);
        if (command.isPresent()) {
            return runCommand(command.get()[0], command.get()[1]);
        }
        String expanded;
        try {
            expanded = expand(text);
        } catch (UncheckedIOException e) {
            return CompletableFuture.failedFuture(e);
        }
        var content = new ArrayList<UserContent>();
        content.add(new TextContent(expanded));
        content.addAll(images);
        var user = AgentMessage.of(new UserMessage(content, Instant.now()));
        return start(() -> {
            compactor.onPrompt();
            // As Pi's _prepareRun: an aborted or failed last response is checked too.
            lastAssistantMessage().ifPresent(message -> compactor.check(message, false));
            // Results held while the run was starting go before its messages, as they would have while idle.
            flushPendingBash();
            var batch = new ArrayList<AgentMessage>();
            promptUpdate().ifPresent(batch::add);
            batch.add(user);
            runToCompletion(() -> agent.prompt(batch));
            return null;
        });
    }

    /**
     * Compacts the context now, as Pi's {@code compact}: the current run is aborted first, and the compaction
     * runs whatever the settings say.
     *
     * @param customInstructions what the summary should focus on, or {@code null}
     * @return the summary written
     * @throws CompactionException if there is nothing to compact, or the summary failed or was cancelled
     */
    public Compactor.Result compact(@Nullable String customInstructions) {
        abort();
        waitForIdle();
        return join(start(() -> compactor.compact(customInstructions)));
    }

    /**
     * Returns whether a compaction is running.
     *
     * @return {@code true} while a summary is being written
     */
    public boolean isCompacting() {
        return compactor.isCompacting();
    }

    /**
     * Adds a listener for compactions, manual and automatic.
     *
     * @param listener called on the thread that compacts
     * @return closes the subscription
     */
    public Subscription subscribeCompaction(Consumer<CompactionEvent> listener) {
        return compactor.subscribe(listener);
    }

    /**
     * Queues a message to be delivered after the current tool calls finish. Skill and prompt commands are
     * expanded, as in {@link #prompt(String, List)}.
     *
     * @param text the message text
     * @throws UncheckedIOException if a skill command's file cannot be read
     * @throws IllegalArgumentException if the text is an extension command, which cannot be queued
     */
    public void steer(String text) {
        rejectExtensionCommand(text);
        agent.steer(expand(text));
    }

    /**
     * Queues a message to be delivered when the run would otherwise stop. Skill and prompt commands are
     * expanded, as in {@link #prompt(String, List)}.
     *
     * @param text the message text
     * @throws UncheckedIOException if a skill command's file cannot be read
     * @throws IllegalArgumentException if the text is an extension command, which cannot be queued
     */
    public void followUp(String text) {
        rejectExtensionCommand(text);
        agent.followUp(expand(text));
    }

    /**
     * Returns whether the text runs an extension's command: {@code /name}, optionally followed by whitespace
     * and arguments, where an extension registered {@code name}.
     *
     * @param text the typed text
     * @return whether {@link #prompt(String, List)} would run an extension command
     */
    public boolean isExtensionCommand(String text) {
        return extensionCommand(text).isPresent();
    }

    /** The command's name and arguments, if the text runs an extension's command. */
    private Optional<String[]> extensionCommand(String text) {
        if (!text.startsWith("/")) {
            return Optional.empty();
        }
        String[] parts = text.substring(1).split("\\s", 2);
        if (!extensions.hasCommand(parts[0])) {
            return Optional.empty();
        }
        return Optional.of(new String[] {parts[0], parts.length > 1 ? parts[1] : ""});
    }

    /** Runs an extension command; the result follows the operation it started, if any. */
    private CompletableFuture<Void> runCommand(String name, String args) {
        CompletableFuture<?> before = currentOperation();
        runExtensionCommand(name, args);
        CompletableFuture<?> after = currentOperation();
        if (after == null || after == before) {
            return CompletableFuture.completedFuture(null);
        }
        return after.handle((ignored, error) -> null);
    }

    private synchronized @Nullable CompletableFuture<?> currentOperation() {
        return operation;
    }

    private void rejectExtensionCommand(String text) {
        extensionCommand(text).ifPresent(command -> {
            throw new IllegalArgumentException("Extension command /" + command[0]
                    + " cannot be queued. Use prompt() or run the command when the agent is idle.");
        });
    }

    /**
     * Returns the prompts, run with {@code /name [args]}.
     *
     * @return the prompts
     */
    public List<Prompt> prompts() {
        return prompts;
    }

    private String expand(String text) {
        return Prompts.expand(SkillInvocation.expand(text, prompt.skills()), prompts);
    }

    /**
     * Returns the skills, listed in the system prompt and run with {@code /skill:name}.
     *
     * @return the skills
     */
    public List<Skill> skills() {
        return prompt.skills();
    }

    /** Aborts the current run and compaction, if any; a run aborted this way is not continued. */
    public void abort() {
        synchronized (this) {
            abortRequested = true;
        }
        agent.abort();
        compactor.abort();
    }

    /** Blocks until no run or compaction is active. */
    public void waitForIdle() {
        CompletableFuture<?> current;
        synchronized (this) {
            current = operation;
        }
        if (current != null) {
            current.handle((ignored, error) -> null).join();
        }
        agent.waitForIdle();
    }

    /**
     * Adds a listener for the session's events.
     *
     * @param listener called for every event on the run's thread; an exception it throws ends the run with an
     *     error message, as {@link Agent#subscribe} describes
     * @return closes the subscription
     */
    public Subscription subscribe(Consumer<AgentEvent> listener) {
        return agent.subscribe(listener);
    }

    /**
     * Sets the model for later runs; the next prompt also updates the prompt's {@code model} section.
     *
     * @param model the model
     */
    public void setModel(Model model) {
        Model previous = agent.state().model();
        agent.setModel(model);
        if (!previous.provider().equals(model.provider()) || !previous.id().equals(model.id())) {
            sessions.appendModelChange(model.provider(), model.id());
        }
        // The current level may not suit the new model.
        setThinkingLevel(agent.state().thinking());
    }

    /**
     * Sets the thinking level for later runs, clamped to what the model supports as Pi does; only a change is
     * recorded in the session.
     *
     * @param thinking the requested level
     * @return the level set
     */
    public ThinkingLevel setThinkingLevel(ThinkingLevel thinking) {
        ThinkingLevel previous = agent.state().thinking();
        ThinkingLevel effective = agent.state().model().clampThinking(thinking);
        agent.setThinkingLevel(effective);
        if (previous != effective) {
            sessions.appendThinkingLevelChange(effective);
        }
        return effective;
    }

    /**
     * Returns the thinking levels the current model supports.
     *
     * @return the levels, lowest first; only {@code off} without reasoning
     */
    public List<ThinkingLevel> thinkingLevels() {
        return agent.state().model().thinkingLevels();
    }

    /**
     * Moves to the next supported thinking level, wrapping around, as Pi's {@code cycleThinkingLevel}.
     *
     * @return the new level, or empty if the model does not support thinking
     */
    public Optional<ThinkingLevel> cycleThinkingLevel() {
        Model model = agent.state().model();
        if (!model.reasoning()) {
            return Optional.empty();
        }
        List<ThinkingLevel> levels = model.thinkingLevels();
        int next = (levels.indexOf(agent.state().thinking()) + 1) % levels.size();
        return Optional.of(setThinkingLevel(levels.get(next)));
    }

    /**
     * Drops the queued steering and follow-up messages, as Pi's {@code clearQueue}, so a UI can put their text
     * back in the editor.
     *
     * @return the dropped messages
     */
    public QueuedMessages clearQueue() {
        return agent.clearQueues();
    }

    /**
     * A user message the conversation can be forked before.
     *
     * @param entryId the message's session entry
     * @param text the message text
     */
    public record ForkMessage(String entryId, String text) {}

    /**
     * Where {@link #navigateTree} left the session.
     *
     * @param moved whether the leaf moved; {@code false} when the entry already was the leaf and stays it
     * @param editorText the text of a selected user or custom message, for the editor; otherwise {@code null}
     */
    public record TreeNavigation(boolean moved, @Nullable String editorText) {}

    /**
     * Returns every user message with text in the session, on any branch, in file order, as Pi's
     * {@code getUserMessagesForForking}.
     *
     * @return the messages
     */
    public List<ForkMessage> userMessagesForForking() {
        var result = new ArrayList<ForkMessage>();
        for (SessionEntry entry : sessions.entries()) {
            if (entry instanceof SessionEntry.MessageEntry(var id, var parent, var time,
                    LlmMessage(UserMessage user))) {
                String text = text(user.content());
                if (!text.isEmpty()) {
                    result.add(new ForkMessage(id, text));
                }
            }
        }
        return result;
    }

    /**
     * Moves the conversation to another point of the session tree, as Pi's {@code navigateTree} without a
     * branch summary: a user or custom message moves the leaf to its parent and returns its text for the
     * editor, any other entry becomes the leaf. The agent then continues from the new branch.
     *
     * @param entryId the selected entry
     * @return where the session is now
     * @throws IllegalStateException if a run is active
     * @throws IllegalArgumentException if there is no such entry
     */
    public TreeNavigation navigateTree(String entryId) {
        if (agent.state().isStreaming()) {
            throw new IllegalStateException(
                    "Wait for the current response to finish before navigating the session tree.");
        }
        SessionEntry target = sessions.entry(entryId)
                .orElseThrow(() -> new IllegalArgumentException("Entry " + entryId + " not found"));
        String newLeafId = target.id();
        String editorText = null;
        if (target instanceof SessionEntry.MessageEntry(var id, var parent, var time, LlmMessage(UserMessage user))) {
            newLeafId = parent;
            editorText = text(user.content());
        } else if (target instanceof SessionEntry.CustomMessageEntry custom) {
            newLeafId = custom.parentId();
            editorText = text(custom.content());
        }
        if (target.id().equals(sessions.leafId()) && target.id().equals(newLeafId)) {
            return new TreeNavigation(false, null);
        }
        if (newLeafId == null) {
            sessions.resetLeaf();
        } else {
            sessions.branch(newLeafId);
        }
        agent.replaceMessages(sessions.buildContext().messages());
        return new TreeNavigation(true, editorText);
    }

    /**
     * Returns the text of the last assistant reply, as Pi's {@code getLastAssistantText}: replies without text
     * that did not end normally (aborted, failed or only calling tools) are skipped.
     *
     * @return the trimmed text, if there is a reply with text
     */
    public Optional<String> lastAssistantText() {
        List<AgentMessage> messages = agent.state().messages();
        for (AgentMessage message : messages.reversed()) {
            if (!(message instanceof LlmMessage(AssistantMessage assistant))) {
                continue;
            }
            String text = assistant.content().stream().filter(TextContent.class::isInstance)
                    .map(c -> ((TextContent) c).text()).collect(Collectors.joining());
            if (assistant.stopReason() != StopReason.STOP && text.isBlank()) {
                continue;
            }
            return text.isBlank() ? Optional.empty() : Optional.of(text.strip());
        }
        return Optional.empty();
    }

    /**
     * Returns a snapshot of the session's state.
     *
     * @return the agent's current state
     */
    public AgentState state() {
        return agent.state();
    }

    /**
     * Returns the system prompt as the model currently sees it.
     *
     * @return the rendered prompt replayed from the transcript
     */
    public String systemPrompt() {
        return agent.state().systemPrompt();
    }

    /**
     * Returns the session manager the conversation is recorded in.
     *
     * @return the session manager
     */
    public SessionManager sessionManager() {
        return sessions;
    }

    /**
     * Returns the underlying agent, for hooks and features the session does not wrap.
     *
     * @return the agent
     */
    public Agent agent() {
        return agent;
    }

    /**
     * Records each finished message, as Pi's {@code message_end} handling: model messages as message entries,
     * custom messages as custom message entries. Summaries have their own entries, written where they are made.
     */
    private void persist(AgentEvent event) {
        compactor.onEvent(event);
        if (event instanceof AgentEvent.MessageEnd(LlmMessage(AssistantMessage assistant))) {
            lastAssistant = assistant;
        }
        if (event instanceof AgentEvent.MessageEnd(AgentMessage message)) {
            switch (message) {
                case LlmMessage llm -> sessions.appendMessage(llm);
                case SessionMessage.CustomMessage custom -> sessions.appendCustomMessageEntry(
                        custom.customType(), custom.content(), custom.display(), custom.details());
                default -> { }
            }
        }
    }

    /**
     * Returns the slash commands the session's extensions registered.
     *
     * @return the commands, in registration order
     */
    public List<ExtensionCommand> extensionCommands() {
        return extensions.commands();
    }

    /**
     * Runs an extension's slash command on the calling thread; a command that throws is reported to the
     * session's extension error handler.
     *
     * @param name the command's name, without the slash
     * @param args the text after the name
     * @return whether an extension registered the command
     */
    public boolean runExtensionCommand(String name, String args) {
        return extensions.runCommand(name, args);
    }

    /**
     * Runs a shell command the user typed, without the model, as Pi's {@code executeBash}: in the working
     * directory with {@link BashTool#DEFAULT_SHELL}, without a timeout. The result is recorded as a
     * {@link CodingMessage.BashExecution} that the model sees on its next request, unless excluded. A result
     * that arrives while a run or compaction is active is recorded when it ends, so it cannot come between a
     * tool call and its result.
     *
     * @param command the command
     * @param excludeFromContext whether to keep the command and output from the model
     * @param onOutput receives the output as text while the command runs
     * @return how the command ended
     * @throws IOException if the shell cannot be started
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public BashResult executeBash(String command, boolean excludeFromContext, Consumer<String> onOutput)
            throws IOException, InterruptedException {
        var cancel = CancellationToken.create();
        bashRuns.add(cancel);
        try {
            BashResult result = BashExecutor.run(BashTool.DEFAULT_SHELL, command, cwd, cancel, onOutput);
            recordBash(new CodingMessage.BashExecution(command, result.output(), result.exitCode(),
                    result.cancelled(), result.truncated(), result.fullOutputPath(), result.fullOutputError(),
                    excludeFromContext, Instant.now()));
            return result;
        } finally {
            bashRuns.remove(cancel);
        }
    }

    /** Cancels the commands {@link #executeBash} is running; each still returns its output so far. */
    public void abortBash() {
        bashRuns.forEach(CancellationToken::cancel);
    }

    /**
     * Returns whether {@link #executeBash} is running a command.
     *
     * @return {@code true} while a command runs
     */
    public boolean isBashRunning() {
        return !bashRuns.isEmpty();
    }

    private synchronized void recordBash(CodingMessage.BashExecution message) {
        if (operationActive || agent.state().isStreaming()) {
            pendingBash.add(message);
        } else {
            appendBash(message);
        }
    }

    private synchronized void flushPendingBash() {
        pendingBash.forEach(this::appendBash);
        pendingBash.clear();
    }

    private synchronized void endOperation() {
        flushPendingBash();
        operationActive = false;
    }

    /** Writes the message to the session and rebuilds the agent's context from it, as Pi does. */
    private void appendBash(CodingMessage.BashExecution message) {
        sessions.appendMessage(message);
        agent.replaceMessages(sessions.buildContext().messages());
    }

    /** Runs an operation on a thread of its own; one at a time, as the agent runs one prompt at a time. */
    private synchronized <T> CompletableFuture<T> start(Supplier<T> body) {
        if (operation != null && !operation.isDone() || agent.state().isStreaming()) {
            return CompletableFuture.failedFuture(new IllegalStateException(BUSY));
        }
        abortRequested = false;
        var future = new CompletableFuture<T>();
        operation = future;
        operationActive = true;
        Thread.ofVirtual().name("piji-session").start(() -> {
            T result;
            try {
                result = body.get();
            } catch (RuntimeException | Error e) {
                endOperation();
                future.completeExceptionally(e);
                return;
            }
            endOperation();
            future.complete(result);
        });
        return future;
    }

    /**
     * Runs the agent, then continues it while Pi's post-run handling asks to: after an overflow compaction that
     * retries the turn, or for messages queued after the loop finished.
     */
    private void runToCompletion(Supplier<CompletableFuture<Void>> run) {
        Supplier<CompletableFuture<Void>> next = run;
        while (true) {
            CompletableFuture<Void> future;
            synchronized (this) {
                if (abortRequested) {
                    return;
                }
                lastAssistant = null;
                future = next.get();
            }
            join(future);
            AssistantMessage message = lastAssistant;
            boolean again = message != null && compactor.check(message, true) || agent.hasQueuedMessages();
            synchronized (this) {
                if (!again || abortRequested) {
                    return;
                }
            }
            next = agent::continueRun;
        }
    }

    /** Pi's {@code prepareNextTurn} wrapper: compact first, then let the caller's hook see the new context. */
    private PrepareNextTurn.@Nullable Update prepareNextTurn(PrepareNextTurn.Turn turn, PrepareNextTurn next) {
        List<AgentMessage> compacted = compactor.beforeNextTurn();
        if (compacted == null) {
            return next.prepare(turn);
        }
        var replaced = new PrepareNextTurn.Turn(turn.message(), turn.toolResults(),
                new AgentContext(compacted, turn.context().tools()), turn.newMessages());
        PrepareNextTurn.Update update = next.prepare(replaced);
        if (update == null) {
            return new PrepareNextTurn.Update(compacted, null, null, null);
        }
        return new PrepareNextTurn.Update(update.messages() != null ? update.messages() : compacted,
                update.append(), update.model(), update.thinking());
    }

    private Optional<AssistantMessage> lastAssistantMessage() {
        for (AgentMessage message : agent.state().messages().reversed()) {
            if (message instanceof LlmMessage llm && llm.message() instanceof AssistantMessage assistant) {
                return Optional.of(assistant);
            }
        }
        return Optional.empty();
    }

    private static <T> T join(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        }
    }

    private static String text(List<UserContent> content) {
        return content.stream().filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text()).collect(Collectors.joining("\n"));
    }

    /** A system message with the sections that changed since the transcript's prompt, if any. */
    private Optional<AgentMessage> promptUpdate() {
        AgentState state = agent.state();
        var current = Transcripts.currentSystemMessage(AgentMessage.llmMessages(state.messages()));
        Map<String, ? extends @Nullable String> previous =
                current.<Map<String, ? extends @Nullable String>>map(SystemMessage::sections).orElse(Map.of());
        SequencedMap<String, String> wanted = prompt.withModel(state.model()).sections();
        var patch = SystemPrompt.diff(previous, wanted);
        if (patch.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(AgentMessage.of(new SystemMessage("", patch, List.of(), List.of(), Instant.now())));
    }
}
