package com.goodspb.piji.coding;

import com.goodspb.piji.agent.Agent;
import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentOptions;
import com.goodspb.piji.agent.AgentState;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.QueuedMessages;
import com.goodspb.piji.agent.Subscription;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.compaction.FileOperations;
import com.goodspb.piji.coding.extension.ExtensionCommand;
import com.goodspb.piji.coding.internal.BashExecutor;
import com.goodspb.piji.coding.internal.Extensions;
import com.goodspb.piji.coding.resources.Prompt;
import com.goodspb.piji.coding.resources.Prompts;
import com.goodspb.piji.coding.resources.Skill;
import com.goodspb.piji.coding.resources.SkillInvocation;
import com.goodspb.piji.coding.session.SessionManager;
import com.goodspb.piji.coding.tools.BashTool;
import com.goodspb.piji.session.CompactionEvent;
import com.goodspb.piji.session.SessionAgent;
import com.goodspb.piji.session.SessionAgentOptions;
import com.goodspb.piji.session.SessionEntry;
import com.goodspb.piji.session.compaction.CompactionException;
import com.goodspb.piji.session.compaction.CompactionPrompts;
import com.goodspb.piji.session.compaction.CompactionResult;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * A coding agent session: a {@link SessionAgent} with the coding tools and the structured system prompt, recorded in
 * a {@link SessionManager}.
 *
 * <p>A new transcript starts with one system message holding every prompt section and the tool declarations.
 * Before each prompt the session rebuilds the sections for the current model and, when any changed, sends a
 * system message with only the changes ahead of the user message; earlier messages are never rewritten.
 *
 * <p>Every message the agent finishes is appended to the session manager, and so are model and thinking level
 * changes, as Pi does. A session manager that already holds messages is continued from its current branch;
 * the next prompt then patches whatever prompt sections differ from the recorded ones. Starting a new session in the
 * manager, or forking it, does not affect an agent session created before; create another one for it.
 *
 * <p>The context is compacted as Pi does: before a prompt and between turns when it has grown past the model's
 * window minus {@code reserveTokens}, after a run whose response overflowed it (retrying the turn once), and on
 * {@link #compact}. A prompt's future completes only after that recovery, so a UI can treat it as one run.
 */
public final class AgentSession {

    private final SessionAgent core;
    private final List<Skill> skills;
    private final SessionManager sessions;
    private final List<Prompt> prompts;
    private final Path cwd;
    private final Extensions extensions;
    private final Set<CancellationToken> bashRuns = ConcurrentHashMap.newKeySet();
    /** The run started last, for commands that start one. */
    private volatile @Nullable CompletableFuture<Void> lastRun;

    private AgentSession(SessionAgent core, SessionOptions options, Extensions extensions) {
        this.core = core;
        this.skills = options.skills();
        this.sessions = options.sessionManager();
        this.prompts = options.prompts();
        this.cwd = options.agent().cwd();
        this.extensions = extensions;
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
        // Other kinds of messages stay out of the session file; bash executions are added with addMessage.
        var core = SessionAgent.create(new SessionAgentOptions(agentOptions, options.sessionManager().session(),
                model -> prompt.withModel(model).sections(), options.compaction(), CompactionPrompts.DEFAULT,
                FileOperations::collect, message -> false));
        var session = new AgentSession(core, options, extensions);
        extensions.bind(new SessionExtensionContext(session, agentOptions.cwd(), options.extensionErrors(),
                options.notifications()));
        core.subscribe(extensions::onEvent);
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
        CompletableFuture<Void> run = core.prompt(expanded, images);
        if (!run.isCompletedExceptionally()) {
            lastRun = run;
        }
        return run;
    }

    /**
     * Compacts the context now, as Pi's {@code compact}: the current run is aborted first, and the compaction
     * runs whatever the settings say.
     *
     * @param customInstructions what the summary should focus on, or {@code null}
     * @return the summary written
     * @throws CompactionException if there is nothing to compact, or the summary failed or was cancelled
     */
    public CompactionResult compact(@Nullable String customInstructions) {
        return core.compact(customInstructions);
    }

    /**
     * Returns whether a compaction is running.
     *
     * @return {@code true} while a summary is being written
     */
    public boolean isCompacting() {
        return core.isCompacting();
    }

    /**
     * Adds a listener for compactions, manual and automatic.
     *
     * @param listener called on the thread that compacts
     * @return closes the subscription
     */
    public Subscription subscribeCompaction(Consumer<CompactionEvent> listener) {
        return core.subscribeCompaction(listener);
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
        core.steer(expand(text));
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
        core.followUp(expand(text));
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
        CompletableFuture<Void> before = lastRun;
        runExtensionCommand(name, args);
        CompletableFuture<Void> after = lastRun;
        if (after == null || after == before) {
            return CompletableFuture.completedFuture(null);
        }
        return after.handle((ignored, error) -> null);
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
        return Prompts.expand(SkillInvocation.expand(text, skills), prompts);
    }

    /**
     * Returns the skills, listed in the system prompt and run with {@code /skill:name}.
     *
     * @return the skills
     */
    public List<Skill> skills() {
        return skills;
    }

    /** Aborts the current run and compaction, if any; a run aborted this way is not continued. */
    public void abort() {
        core.abort();
    }

    /** Blocks until no run or compaction is active. */
    public void waitForIdle() {
        core.waitForIdle();
    }

    /**
     * Adds a listener for the session's events.
     *
     * @param listener called for every event on the run's thread; an exception it throws ends the run with an
     *     error message, as {@link Agent#subscribe} describes
     * @return closes the subscription
     */
    public Subscription subscribe(Consumer<AgentEvent> listener) {
        return core.subscribe(listener);
    }

    /**
     * Sets the model for later runs; the next prompt also updates the prompt's {@code model} section.
     *
     * @param model the model
     */
    public void setModel(Model model) {
        core.setModel(model);
    }

    /**
     * Sets the thinking level for later runs, clamped to what the model supports as Pi does; only a change is
     * recorded in the session.
     *
     * @param thinking the requested level
     * @return the level set
     */
    public ThinkingLevel setThinkingLevel(ThinkingLevel thinking) {
        return core.setThinkingLevel(thinking);
    }

    /**
     * Returns the thinking levels the current model supports.
     *
     * @return the levels, lowest first; only {@code off} without reasoning
     */
    public List<ThinkingLevel> thinkingLevels() {
        return core.thinkingLevels();
    }

    /**
     * Moves to the next supported thinking level, wrapping around, as Pi's {@code cycleThinkingLevel}.
     *
     * @return the new level, or empty if the model does not support thinking
     */
    public Optional<ThinkingLevel> cycleThinkingLevel() {
        return core.cycleThinkingLevel();
    }

    /**
     * Drops the queued steering and follow-up messages, as Pi's {@code clearQueue}, so a UI can put their text
     * back in the editor.
     *
     * @return the dropped messages
     */
    public QueuedMessages clearQueue() {
        return core.clearQueue();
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
        if (core.state().isStreaming()) {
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
        core.branch(newLeafId);
        return new TreeNavigation(true, editorText);
    }

    /**
     * Returns the text of the last assistant reply, as Pi's {@code getLastAssistantText}: replies without text
     * that did not end normally (aborted, failed or only calling tools) are skipped.
     *
     * @return the trimmed text, if there is a reply with text
     */
    public Optional<String> lastAssistantText() {
        return core.lastAssistantText();
    }

    /**
     * Returns a snapshot of the session's state.
     *
     * @return the agent's current state
     */
    public AgentState state() {
        return core.state();
    }

    /**
     * Returns the system prompt as the model currently sees it.
     *
     * @return the rendered prompt replayed from the transcript
     */
    public String systemPrompt() {
        return core.systemPrompt();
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
        return core.agent();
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
            core.addMessage(new CodingMessage.BashExecution(command, result.output(), result.exitCode(),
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

    private static String text(List<UserContent> content) {
        return content.stream().filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text()).collect(Collectors.joining("\n"));
    }
}
