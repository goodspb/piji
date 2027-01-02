package com.goodspb.piji.session;

import com.goodspb.piji.agent.Agent;
import com.goodspb.piji.agent.AgentContext;
import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.agent.AgentState;
import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.PrepareNextTurn;
import com.goodspb.piji.agent.QueuedMessages;
import com.goodspb.piji.agent.Subscription;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.SessionContext.ModelRef;
import com.goodspb.piji.session.compaction.CompactionException;
import com.goodspb.piji.session.compaction.CompactionResult;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.SequencedMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * An {@link Agent} whose conversation is kept in a {@link Session}, so it can be continued later, by another process
 * if need be, and can grow past the model's context window.
 *
 * <p>Every message the agent finishes is appended to the session, and so are model and thinking level changes. A
 * session that already holds messages is continued from its current branch. The system prompt comes from
 * {@link PromptSections}: a new session starts with all of them, and before each later prompt a system message
 * brings the model only the sections that changed. Earlier messages are never rewritten.
 *
 * <p>The context is compacted before a prompt and between turns when it has grown past the model's window minus
 * {@code reserveTokens}, after a run whose response overflowed it (retrying the turn once), and on {@link #compact}.
 * A prompt's future completes only after that recovery, so a UI can treat it as one run.
 *
 * <p>When the store fails to write, or another writer added to the session, the run ends with an error and the
 * context goes back to what the session holds. After another writer's change, open the session again to go on.
 */
public final class SessionAgent {

    private static final String BUSY = "Agent is already processing a prompt. Use steer() or followUp() to queue "
            + "messages, or wait for completion.";

    private final Agent agent;
    private final Session session;
    private final SessionAgentOptions options;
    private final SessionCompactor compactor;
    /** Messages added during an operation, recorded when it ends. Guarded by {@code this}. */
    private final Queue<AppMessage> pending = new ArrayDeque<>();
    private @Nullable CompletableFuture<?> operation;
    /** Whether an operation runs; cleared together with flushing {@link #pending}. Guarded by {@code this}. */
    private boolean operationActive;
    private boolean abortRequested;
    private volatile @Nullable AssistantMessage lastAssistant;
    /** Whether a finished message could not be recorded, so the agent's context is ahead of the session. */
    private volatile boolean recordingFailed;

    private SessionAgent(SessionAgentOptions options) {
        PrepareNextTurn next = options.agent().prepareNextTurn();
        this.agent = new Agent(options.agent().toBuilder().systemPrompt(null)
                .prepareNextTurn(turn -> prepareNextTurn(turn, next)).build());
        this.session = options.session();
        this.options = options;
        this.compactor = new SessionCompactor(agent, options);
    }

    /**
     * Creates an idle agent for a session.
     *
     * @param options how the agent runs
     * @return the agent
     * @throws SessionException if the session's store fails, or another writer added to the session
     */
    public static SessionAgent create(SessionAgentOptions options) {
        var result = new SessionAgent(options);
        Model model = options.agent().model();
        // As Pi's createAgentSession, a level the model cannot use is clamped, so off without reasoning.
        ThinkingLevel thinking = model.clampThinking(options.agent().thinking());
        result.agent.setThinkingLevel(thinking);
        SessionContext restored = options.session().buildContext();
        if (restored.messages().isEmpty()) {
            result.begin(model, thinking);
        } else {
            result.restore(restored, model, thinking);
        }
        result.agent.subscribe(result::record);
        return result;
    }

    /** Starts a new transcript with one system message holding the whole prompt and the tool declarations. */
    private void begin(Model model, ThinkingLevel thinking) {
        // Recorded first so a resumed session can restore them, as Pi's createAgentSession does.
        session.appendModelChange(model.provider(), model.id());
        session.appendThinkingLevelChange(thinking);
        var definitions = options.agent().tools().stream().map(AgentTool::definition).toList();
        SequencedMap<String, String> sections = options.prompt().sections(model);
        if (sections.isEmpty() && definitions.isEmpty()) {
            agent.replaceMessages(List.of());
            return;
        }
        // A fixed timestamp, as in Agent, so the same options always give the same transcript.
        var head = AgentMessage.of(new SystemMessage("", sections, definitions, List.of(), Instant.EPOCH));
        session.appendMessage(head);
        agent.replaceMessages(List.of(head));
    }

    private void restore(SessionContext restored, Model model, ThinkingLevel thinking) {
        agent.replaceMessages(restored.messages());
        if (!new ModelRef(model.provider(), model.id()).equals(restored.model())) {
            session.appendModelChange(model.provider(), model.id());
        }
        boolean thinkingRecorded = session.branchPath().stream()
                .anyMatch(SessionEntry.ThinkingLevelChangeEntry.class::isInstance);
        if (!thinkingRecorded || restored.thinkingLevel() != thinking) {
            session.appendThinkingLevelChange(thinking);
        }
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
     * Starts a run with a user message holding text and images.
     *
     * @param text the message text
     * @param images images to attach after the text
     * @return completes when the run ends; failed if a run is already active
     */
    public CompletableFuture<Void> prompt(String text, List<ImageContent> images) {
        var content = new ArrayList<UserContent>();
        content.add(new TextContent(text));
        content.addAll(images);
        return prompt(List.of(AgentMessage.of(new UserMessage(content, Instant.now()))));
    }

    /**
     * Starts a run with some messages, such as a {@link SessionMessage.CustomMessage} with background for the
     * user message after it.
     *
     * @param messages the messages, at least one
     * @return completes when the run ends; failed if a run is already active
     * @throws IllegalArgumentException if there are no messages
     */
    public CompletableFuture<Void> prompt(List<? extends AgentMessage> messages) {
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("A prompt needs at least one message");
        }
        List<AgentMessage> prompts = List.copyOf(messages);
        return start(() -> {
            compactor.onPrompt();
            // As Pi's _prepareRun: an aborted or failed last response is checked too.
            lastAssistantMessage().ifPresent(message -> compactor.check(message, false));
            // Messages held while the run was starting go before its messages, as they would have while idle.
            flushPending();
            var batch = new ArrayList<AgentMessage>();
            promptUpdate().ifPresent(batch::add);
            batch.addAll(prompts);
            runToCompletion(() -> agent.prompt(batch));
            return null;
        });
    }

    /**
     * Queues a message to be delivered after the current tool calls finish.
     *
     * @param text the message text
     */
    public void steer(String text) {
        agent.steer(text);
    }

    /**
     * Queues a message to be delivered when the run would otherwise stop.
     *
     * @param text the message text
     */
    public void followUp(String text) {
        agent.followUp(text);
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
     * Adds a message to the conversation without starting a run; the model sees what it stands for on its next
     * request. A message that arrives while a run or compaction is active is recorded when it ends, so it cannot
     * come between a tool call and its result; if it cannot be recorded then, the run's future fails.
     *
     * @param message the message
     * @throws IllegalArgumentException for a summary, or a message the session's store cannot hold
     * @throws SessionException if another writer added to the session
     */
    public synchronized void addMessage(AppMessage message) {
        if (isSummary(message)) {
            throw new IllegalArgumentException("Summaries are added by the session itself");
        }
        if (operationActive || agent.state().isStreaming()) {
            pending.add(message);
        } else {
            append(message);
        }
    }

    /**
     * Compacts the context now: the current run is aborted first, and the compaction runs whatever the settings
     * say.
     *
     * @param customInstructions what the summary should focus on, or {@code null}
     * @return the summary written
     * @throws CompactionException if there is nothing to compact, or the summary failed or was cancelled
     */
    public CompactionResult compact(@Nullable String customInstructions) {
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
     * Adds a listener for the agent's events.
     *
     * @param listener called for every event on the run's thread; an exception it throws ends the run with an
     *     error message, as {@link Agent#subscribe} describes
     * @return closes the subscription
     */
    public Subscription subscribe(Consumer<AgentEvent> listener) {
        return agent.subscribe(listener);
    }

    /**
     * Continues the conversation from another entry; what came after it stays in the session on a branch of its
     * own.
     *
     * @param entryId the entry to continue from, or {@code null} to start over before the first entry
     * @throws IllegalStateException if a run or compaction is active
     * @throws IllegalArgumentException if there is no such entry
     */
    public synchronized void branch(@Nullable String entryId) {
        if (operationActive || agent.state().isStreaming()) {
            throw new IllegalStateException(
                    "Wait for the current response to finish before navigating the session tree.");
        }
        if (entryId == null) {
            session.resetLeaf();
        } else {
            session.branch(entryId);
        }
        rebuildContext();
    }

    /**
     * Sets the model for later runs; the next prompt also updates the system prompt.
     *
     * @param model the model
     */
    public void setModel(Model model) {
        Model previous = agent.state().model();
        agent.setModel(model);
        if (!previous.provider().equals(model.provider()) || !previous.id().equals(model.id())) {
            session.appendModelChange(model.provider(), model.id());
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
            session.appendThinkingLevelChange(effective);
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
     * Returns a snapshot of the agent's state.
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
     * Returns the session the conversation is kept in.
     *
     * @return the session
     */
    public Session session() {
        return session;
    }

    /**
     * Returns the underlying agent, for features this class does not wrap. Start runs with {@link #prompt(String)},
     * not on the agent, which would skip compaction and prompt updates.
     *
     * @return the agent
     */
    public Agent agent() {
        return agent;
    }

    /** Records each finished message. Summaries have their own entries, written where they are made. */
    private void record(AgentEvent event) {
        compactor.onEvent(event);
        if (!(event instanceof AgentEvent.MessageEnd(AgentMessage message))) {
            return;
        }
        if (message instanceof LlmMessage(AssistantMessage assistant)) {
            lastAssistant = assistant;
        }
        try {
            switch (message) {
                case LlmMessage llm -> session.appendMessage(llm);
                case AppMessage app when isRecorded(app) -> appendEntry(app);
                case AppMessage ignored -> { }
            }
        } catch (RuntimeException e) {
            recordingFailed = true;
            throw e;
        }
    }

    private boolean isRecorded(AppMessage message) {
        return message instanceof SessionMessage.CustomMessage
                || !isSummary(message) && options.recordedMessages().test(message);
    }

    private static boolean isSummary(AppMessage message) {
        return message instanceof SessionMessage.CompactionSummary || message instanceof SessionMessage.BranchSummary;
    }

    private void appendEntry(AppMessage message) {
        if (message instanceof SessionMessage.CustomMessage custom) {
            session.appendCustomMessageEntry(custom.customType(), custom.content(), custom.display(),
                    custom.details());
        } else {
            session.appendMessage(message);
        }
    }

    /** Writes the message to the session and rebuilds the agent's context from it, as Pi does. */
    private void append(AppMessage message) {
        appendEntry(message);
        rebuildContext();
    }

    private void rebuildContext() {
        agent.replaceMessages(session.buildContext().messages());
    }

    /** Each message leaves the queue before it is written, so one that cannot be written fails only once. */
    private synchronized void flushPending() {
        for (AppMessage message = pending.poll(); message != null; message = pending.poll()) {
            append(message);
        }
    }

    private synchronized void endOperation() {
        try {
            flushPending();
        } finally {
            operationActive = false;
        }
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
                try {
                    endOperation();
                } catch (RuntimeException | Error again) {
                    e.addSuppressed(again);
                }
                future.completeExceptionally(e);
                return;
            }
            try {
                endOperation();
            } catch (RuntimeException | Error e) {
                future.completeExceptionally(e);
                return;
            }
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
            try {
                join(future);
            } finally {
                dropUnrecorded();
            }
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

    /** Takes messages the store did not accept out of the context, so both hold the same conversation. */
    private void dropUnrecorded() {
        if (recordingFailed) {
            recordingFailed = false;
            rebuildContext();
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

    /** A system message with the sections that changed since the transcript's prompt, if any. */
    private Optional<AgentMessage> promptUpdate() {
        AgentState state = agent.state();
        var current = Transcripts.currentSystemMessage(AgentMessage.llmMessages(state.messages()));
        Map<String, ? extends @Nullable String> previous =
                current.<Map<String, ? extends @Nullable String>>map(SystemMessage::sections).orElse(Map.of());
        var patch = PromptSections.diff(previous, options.prompt().sections(state.model()));
        if (patch.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(AgentMessage.of(new SystemMessage("", patch, List.of(), List.of(), Instant.now())));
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
}
