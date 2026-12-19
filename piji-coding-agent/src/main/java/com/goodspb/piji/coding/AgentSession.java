package com.goodspb.piji.coding;

import com.goodspb.piji.agent.Agent;
import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AgentState;
import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.Subscription;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.session.SessionContext;
import com.goodspb.piji.coding.session.SessionContext.ModelRef;
import com.goodspb.piji.coding.session.SessionEntry;
import com.goodspb.piji.coding.session.SessionManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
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
 */
public final class AgentSession {

    private final Agent agent;
    private final SystemPrompt prompt;
    private final SessionManager sessions;

    private AgentSession(Agent agent, SystemPrompt prompt, SessionManager sessions) {
        this.agent = agent;
        this.prompt = prompt;
        this.sessions = sessions;
    }

    /**
     * Creates an idle session.
     *
     * @param options how the session runs
     * @return the session
     */
    public static AgentSession create(SessionOptions options) {
        var agentOptions = options.agent().toBuilder().systemPrompt(null).build();
        var agent = new Agent(agentOptions);
        var prompt = SystemPrompt.of(agentOptions.cwd())
                .withTools(agentOptions.tools())
                .withCustomPrompt(options.customPrompt())
                .withAppendSystemPrompt(options.appendSystemPrompt())
                .withContextFiles(options.contextFiles());
        SessionManager sessions = options.sessionManager();
        SessionContext restored = sessions.buildContext();
        Model model = agentOptions.model();
        ThinkingLevel thinking = agentOptions.thinking();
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
        var session = new AgentSession(agent, prompt, sessions);
        agent.subscribe(session::persist);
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
        var batch = new ArrayList<AgentMessage>();
        promptUpdate().ifPresent(batch::add);
        batch.add(AgentMessage.of(new UserMessage(content, Instant.now())));
        return agent.prompt(batch);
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

    /** Aborts the current run, if any. */
    public void abort() {
        agent.abort();
    }

    /** Blocks until no run is active. */
    public void waitForIdle() {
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
    }

    /**
     * Sets the thinking level for later runs.
     *
     * @param thinking the level
     */
    public void setThinkingLevel(ThinkingLevel thinking) {
        ThinkingLevel previous = agent.state().thinking();
        agent.setThinkingLevel(thinking);
        if (previous != thinking) {
            sessions.appendThinkingLevelChange(thinking);
        }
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
        if (event instanceof AgentEvent.MessageEnd(AgentMessage message)) {
            switch (message) {
                case LlmMessage llm -> sessions.appendMessage(llm);
                case CodingMessage.CustomMessage custom -> sessions.appendCustomMessageEntry(
                        custom.customType(), custom.content(), custom.display(), custom.details());
                default -> { }
            }
        }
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
