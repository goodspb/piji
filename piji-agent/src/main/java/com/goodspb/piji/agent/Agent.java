package com.goodspb.piji.agent;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * A stateful agent: a transcript, tools and a model, plus the loop that runs prompts against them, a port of
 * Pi's {@code Agent}.
 *
 * <p>One run happens at a time, on a new virtual thread. Starting a second run while one is active returns a
 * future that failed with an {@link IllegalStateException}; queue messages with {@link #steer(String)} or
 * {@link #followUp(String)} instead. Listeners are called one at a time, on the run's thread (tool progress
 * may come from the tool's own thread), and must not block.
 *
 * <p>{@link #setModel(Model)}, {@link #setThinkingLevel(ThinkingLevel)} and {@link #setTools(List)} take
 * effect at the next run. All methods are thread-safe.
 */
public final class Agent {

    private final AgentOptions options;
    private final ReentrantLock stateLock = new ReentrantLock();
    private final ReentrantLock eventLock = new ReentrantLock();
    private final List<Consumer<AgentEvent>> listeners = new CopyOnWriteArrayList<>();
    private final MessageQueue steering;
    private final MessageQueue followUps;

    private Model model;
    private ThinkingLevel thinking;
    private List<AgentTool> tools;
    private List<AgentMessage> messages;
    private @Nullable AgentMessage streamingMessage;
    private Set<String> pendingToolCalls = Set.of();
    private @Nullable String errorMessage;
    private @Nullable Run active;

    /** The active run. */
    private record Run(CancellationToken cancel, CompletableFuture<Void> done) {}

    /**
     * Creates an idle agent. The system prompt and tools, if any, become the transcript's first system
     * message.
     *
     * @param options how the agent runs
     */
    public Agent(AgentOptions options) {
        this.options = options;
        this.model = options.model();
        this.thinking = options.thinking();
        this.tools = options.tools();
        this.messages = initialMessages(options);
        this.steering = new MessageQueue(options.steeringMode());
        this.followUps = new MessageQueue(options.followUpMode());
    }

    private static List<AgentMessage> initialMessages(AgentOptions options) {
        String prompt = options.systemPrompt() == null ? "" : options.systemPrompt();
        if (prompt.isEmpty() && options.tools().isEmpty()) {
            return List.of();
        }
        var definitions = options.tools().stream().map(AgentTool::definition).toList();
        // A fixed timestamp, as in Pi, so the same options always give the same transcript.
        return List.of(AgentMessage.of(
                new SystemMessage(prompt, new LinkedHashMap<>(), definitions, List.of(), Instant.EPOCH)));
    }

    /**
     * Returns a snapshot of the agent's state.
     *
     * @return the current state
     */
    public AgentState state() {
        stateLock.lock();
        try {
            return new AgentState(model, thinking, tools, messages, active != null, streamingMessage,
                    pendingToolCalls, errorMessage);
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Sets the model for later runs.
     *
     * @param model the model
     */
    public void setModel(Model model) {
        withState(() -> this.model = model);
    }

    /**
     * Sets the thinking level for later runs.
     *
     * @param thinking the thinking level
     */
    public void setThinkingLevel(ThinkingLevel thinking) {
        withState(() -> this.thinking = thinking);
    }

    /**
     * Sets the tools for later runs. The next request declares the change to the model.
     *
     * @param tools the tools
     * @throws IllegalArgumentException if two tools share a name
     */
    public void setTools(List<? extends AgentTool> tools) {
        List<AgentTool> copy = List.copyOf(tools);
        AgentTools.requireUniqueNames(copy);
        withState(() -> this.tools = copy);
    }

    /**
     * Replaces the transcript, for example to restore a session.
     *
     * @param messages the new transcript
     * @throws IllegalStateException if a run is active
     */
    public void replaceMessages(List<? extends AgentMessage> messages) {
        List<AgentMessage> copy = List.copyOf(messages);
        withState(() -> {
            if (active != null) {
                throw new IllegalStateException("Cannot replace messages while the agent is running");
            }
            this.messages = copy;
        });
    }

    /**
     * Starts a run with a user message.
     *
     * @param text the message text
     * @return completes when the run ends; failed if a run is already active, or if a listener failed on the
     *     events that report a failed run
     */
    public CompletableFuture<Void> prompt(String text) {
        return prompt(text, List.of());
    }

    /**
     * Starts a run with a user message holding text and images.
     *
     * @param text the message text
     * @param images images to attach after the text
     * @return completes when the run ends; failed if a run is already active, or if a listener failed on the
     *     events that report a failed run
     */
    public CompletableFuture<Void> prompt(String text, List<ImageContent> images) {
        return prompt(List.of(userMessage(text, images)));
    }

    /**
     * Starts a run with the given messages. A {@link SystemMessage} among them changes the prompt or tools.
     *
     * @param prompts the messages to add
     * @return completes when the run ends; failed if a run is already active, or if a listener failed on the
     *     events that report a failed run
     */
    public CompletableFuture<Void> prompt(List<? extends AgentMessage> prompts) {
        List<AgentMessage> copy = List.copyOf(prompts);
        return start(false, "Agent is already processing a prompt. Use steer() or followUp() to queue messages,"
                + " or wait for completion.", (loop, context) -> loop.run(copy, context));
    }

    /**
     * Continues from the transcript without a new message, for example to retry after an error. When the
     * transcript ends with an assistant message, queued steering or follow-up messages start the run instead.
     *
     * @return completes when the run ends; failed if a run is active, the transcript holds no messages to
     *     continue from, or it ends with an assistant message and nothing is queued
     */
    public CompletableFuture<Void> continueRun() {
        stateLock.lock();
        try {
            if (active != null) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Agent is already processing. Wait for completion before continuing."));
            }
            if (messages.stream().allMatch(Agent::isSystem)) {
                return CompletableFuture.failedFuture(new IllegalStateException("No messages to continue from"));
            }
            if (messages.getLast() instanceof LlmMessage(AssistantMessage last)) {
                List<AgentMessage> queued = steering.drain();
                boolean fromSteering = !queued.isEmpty();
                if (!fromSteering) {
                    queued = followUps.drain();
                }
                if (queued.isEmpty()) {
                    return CompletableFuture.failedFuture(
                            new IllegalStateException("Cannot continue from an assistant message"));
                }
                List<AgentMessage> prompts = queued;
                return start(fromSteering, "", (loop, context) -> loop.run(prompts, context));
            }
            return start(false, "", AgentLoop::continueRun);
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Queues a user message to add after the current batch of tool calls finishes.
     *
     * @param text the message text
     */
    public void steer(String text) {
        steer(userMessage(text, List.of()));
    }

    /**
     * Queues a message to add after the current batch of tool calls finishes.
     *
     * @param message the message
     */
    public void steer(AgentMessage message) {
        withState(() -> steering.add(message));
    }

    /**
     * Queues a user message to add when the agent would otherwise stop.
     *
     * @param text the message text
     */
    public void followUp(String text) {
        followUp(userMessage(text, List.of()));
    }

    /**
     * Queues a message to add when the agent would otherwise stop.
     *
     * @param message the message
     */
    public void followUp(AgentMessage message) {
        withState(() -> followUps.add(message));
    }

    /**
     * Drops every queued steering and follow-up message, as Pi's {@code clearAllQueues}.
     *
     * @return the dropped messages, so a UI can give them back to the user
     */
    public QueuedMessages clearQueues() {
        stateLock.lock();
        try {
            return new QueuedMessages(steering.clear(), followUps.clear());
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Returns whether steering or follow-up messages are queued.
     *
     * @return {@code true} if a queue is not empty
     */
    public boolean hasQueuedMessages() {
        stateLock.lock();
        try {
            return !steering.isEmpty() || !followUps.isEmpty();
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Returns how many steering and follow-up messages are queued, as Pi's {@code pendingMessageCount}.
     *
     * @return the number of queued messages
     */
    public int queuedMessageCount() {
        stateLock.lock();
        try {
            return steering.size() + followUps.size();
        } finally {
            stateLock.unlock();
        }
    }

    /**
     * Cancels the active run, if any: the request stops, the running tool sees {@link ToolContext#cancel()},
     * remaining tool calls get an error result, and the run ends.
     */
    public void abort() {
        Run run = activeRun();
        if (run != null) {
            run.cancel().cancel();
        }
    }

    /** Blocks until no run is active; a run that failed counts as finished. */
    public void waitForIdle() {
        Run run = activeRun();
        if (run != null) {
            run.done().handle((ignored, error) -> null).join();
        }
    }

    /**
     * Adds a listener for the agent's events.
     *
     * @param listener called for every event on the run's thread; an exception it throws ends the run with an
     *     error message, and if it throws again for that message, the run's future fails
     * @return closes the subscription
     */
    public Subscription subscribe(Consumer<AgentEvent> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    private interface RunBody {
        List<AgentMessage> run(AgentLoop loop, AgentContext context);
    }

    /** Starts a run; call with or without the state lock held. */
    private CompletableFuture<Void> start(boolean skipFirstSteering, String busyMessage, RunBody body) {
        stateLock.lock();
        try {
            if (active != null) {
                return CompletableFuture.failedFuture(new IllegalStateException(busyMessage));
            }
            var run = new Run(CancellationToken.create(), new CompletableFuture<>());
            active = run;
            streamingMessage = null;
            errorMessage = null;
            var loop = new AgentLoop(loopOptions(), new Queues(skipFirstSteering), run.cancel(), this::dispatch);
            var context = new AgentContext(messages, tools);
            Thread.ofVirtual().name("piji-agent").start(() -> execute(run, loop, context, body));
            return run.done();
        } finally {
            stateLock.unlock();
        }
    }

    private void execute(Run run, AgentLoop loop, AgentContext context, RunBody body) {
        RuntimeException unreported = null;
        try {
            body.run(loop, context);
        } catch (RuntimeException e) {
            try {
                reportFailure(e, run.cancel().isCancelled());
            } catch (RuntimeException again) {
                // A listener also failed on the failure events, as when a session file cannot be written: like
                // Pi's prompt(), the run's future fails.
                if (again != e) {
                    again.addSuppressed(e);
                }
                unreported = again;
            }
        } finally {
            withState(() -> {
                streamingMessage = null;
                pendingToolCalls = Set.of();
                active = null;
            });
            if (unreported == null) {
                run.done().complete(null);
            } else {
                run.done().completeExceptionally(unreported);
            }
        }
    }

    /** The loop reports its own failures; this covers anything that escapes it, as Pi's handleRunFailure. */
    private void reportFailure(RuntimeException e, boolean aborted) {
        Model current = state().model();
        var failure = new AssistantMessage(List.of(), current.api(), current.provider(), current.id(), Usage.EMPTY,
                aborted ? StopReason.ABORTED : StopReason.ERROR, ToolRunner.describe(e), Instant.now());
        AgentMessage wrapped = AgentMessage.of(failure);
        dispatch(new AgentEvent.MessageStart(wrapped));
        dispatch(new AgentEvent.MessageEnd(wrapped));
        dispatch(new AgentEvent.TurnEnd(failure, List.of()));
        dispatch(new AgentEvent.AgentEnd(List.of(wrapped)));
    }

    /** The options of one run: current model, thinking and tools, and a hook that tracks replaced transcripts. */
    private AgentOptions loopOptions() {
        PrepareNextTurn hook = options.prepareNextTurn();
        PrepareNextTurn tracking = turn -> {
            PrepareNextTurn.Update update = hook.prepare(turn);
            if (update != null && update.messages() != null) {
                List<AgentMessage> replaced = update.messages();
                withState(() -> messages = replaced);
            }
            return update;
        };
        return options.toBuilder()
                .model(model)
                .thinking(thinking)
                .tools(tools)
                .prepareNextTurn(tracking)
                .build();
    }

    /**
     * Updates the state from an event, then calls the listeners; one event at a time. As in Pi, an exception
     * from a listener is not caught: it stops the loop, which then ends the run with an error message.
     */
    private void dispatch(AgentEvent event) {
        eventLock.lock();
        try {
            withState(() -> apply(event));
            for (Consumer<AgentEvent> listener : listeners) {
                listener.accept(event);
            }
        } finally {
            eventLock.unlock();
        }
    }

    private void apply(AgentEvent event) {
        switch (event) {
            case AgentEvent.MessageStart start -> streamingMessage = start.message();
            case AgentEvent.MessageUpdate update -> streamingMessage = update.message();
            case AgentEvent.MessageEnd end -> {
                streamingMessage = null;
                var next = new ArrayList<>(messages);
                next.add(end.message());
                messages = List.copyOf(next);
            }
            case AgentEvent.ToolExecutionStart start -> pendingToolCalls = with(start.toolCallId(), true);
            case AgentEvent.ToolExecutionEnd end -> pendingToolCalls = with(end.toolCallId(), false);
            case AgentEvent.TurnEnd end -> {
                if (end.message().errorMessage() != null) {
                    errorMessage = end.message().errorMessage();
                }
            }
            case AgentEvent.AgentEnd end -> streamingMessage = null;
            case AgentEvent.AgentStart start -> { }
            case AgentEvent.TurnStart start -> { }
            case AgentEvent.ToolExecutionUpdate update -> { }
        }
    }

    private Set<String> with(String toolCallId, boolean add) {
        var next = new HashSet<>(pendingToolCalls);
        if (add) {
            next.add(toolCallId);
        } else {
            next.remove(toolCallId);
        }
        return Set.copyOf(next);
    }

    private @Nullable Run activeRun() {
        stateLock.lock();
        try {
            return active;
        } finally {
            stateLock.unlock();
        }
    }

    private void withState(Runnable change) {
        stateLock.lock();
        try {
            change.run();
        } finally {
            stateLock.unlock();
        }
    }

    private static boolean isSystem(AgentMessage message) {
        return message instanceof LlmMessage(SystemMessage system);
    }

    private static AgentMessage userMessage(String text, List<ImageContent> images) {
        var content = new ArrayList<UserContent>();
        content.add(new TextContent(text));
        content.addAll(images);
        return AgentMessage.of(new UserMessage(content, Instant.now()));
    }

    /** Drains the agent's queues for the loop. */
    private final class Queues implements LoopQueues {
        private boolean skipFirstSteering;

        Queues(boolean skipFirstSteering) {
            this.skipFirstSteering = skipFirstSteering;
        }

        @Override
        public List<AgentMessage> takeSteering() {
            if (skipFirstSteering) {
                skipFirstSteering = false;
                return List.of();
            }
            return drain(steering);
        }

        @Override
        public List<AgentMessage> takeFollowUps() {
            return drain(followUps);
        }

        private List<AgentMessage> drain(MessageQueue queue) {
            stateLock.lock();
            try {
                return queue.drain();
            } finally {
                stateLock.unlock();
            }
        }
    }
}
