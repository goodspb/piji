package com.goodspb.piji.agent;

import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * One run of the agent loop, a port of Pi's {@code runLoop} (SPEC 5.5).
 *
 * <p>A turn adds the pending messages, streams one assistant response and runs its tool calls. Turns repeat
 * while the model calls tools or steering messages wait; when the run would stop, queued follow-ups start
 * another round. A failed or aborted response ends the run. An exception from the loop itself, such as a
 * throwing hook, becomes an assistant message with {@link StopReason#ERROR}, and the run ends normally.
 *
 * <p>A loop instance runs once, on the calling thread; events go to {@code emit} on that thread, except
 * {@link AgentEvent.ToolExecutionUpdate}, which comes from whatever thread the tool updates on.
 */
final class AgentLoop {

    private final AgentOptions options;
    private final LoopQueues queues;
    private final CancellationToken cancel;
    private final Consumer<AgentEvent> emit;
    private final ToolRunner tools;

    private final List<AgentMessage> transcript = new ArrayList<>();
    private final List<AgentMessage> newMessages = new ArrayList<>();
    private List<AgentTool> currentTools = List.of();
    private Model model;
    private ThinkingLevel thinking;

    /**
     * Creates a loop.
     *
     * @param options the agent options; the model and thinking level are where the run starts
     * @param queues where steering and follow-up messages come from
     * @param cancel cancels the run
     * @param emit receives the events
     */
    AgentLoop(AgentOptions options, LoopQueues queues, CancellationToken cancel, Consumer<AgentEvent> emit) {
        this.options = options;
        this.queues = queues;
        this.cancel = cancel;
        this.emit = emit;
        this.tools = new ToolRunner(options, cancel, emit);
        this.model = options.model();
        this.thinking = options.thinking();
    }

    /**
     * Runs the loop with new prompt messages.
     *
     * @param prompts the messages to add first
     * @param context the transcript and tools to start from
     * @return the messages the run added
     */
    List<AgentMessage> run(List<AgentMessage> prompts, AgentContext context) {
        var pending = new ArrayList<>(prompts);
        return start(context, pending);
    }

    /**
     * Continues from the transcript without adding a message, for example to retry after an error.
     *
     * @param context the transcript and tools to start from
     * @return the messages the run added
     * @throws IllegalStateException if the transcript is empty or ends with an assistant message
     */
    List<AgentMessage> continueRun(AgentContext context) {
        List<AgentMessage> messages = context.messages();
        if (messages.isEmpty()) {
            throw new IllegalStateException("Cannot continue: no messages in context");
        }
        if (messages.getLast() instanceof LlmMessage(AssistantMessage last)) {
            throw new IllegalStateException("Cannot continue from an assistant message");
        }
        return start(context, new ArrayList<>());
    }

    private List<AgentMessage> start(AgentContext context, List<AgentMessage> pending) {
        transcript.addAll(context.messages());
        currentTools = context.tools();
        emit.accept(new AgentEvent.AgentStart());
        emit.accept(new AgentEvent.TurnStart());
        try {
            pending.addAll(queues.takeSteering());
            loop(pending);
        } catch (RuntimeException e) {
            AssistantMessage failure = failure(StopReason.ERROR, ToolRunner.describe(e));
            addAndAnnounce(AgentMessage.of(failure));
            emit.accept(new AgentEvent.TurnEnd(failure, List.of()));
        }
        List<AgentMessage> added = List.copyOf(newMessages);
        emit.accept(new AgentEvent.AgentEnd(added));
        return added;
    }

    private void loop(List<AgentMessage> initial) {
        List<AgentMessage> pending = initial;
        PrepareNextTurn.@Nullable Turn lastTurn = null;
        while (true) {
            boolean moreToolCalls = true;
            while (moreToolCalls || !pending.isEmpty()) {
                List<AgentMessage> batch = new ArrayList<>();
                if (lastTurn != null) {
                    batch.addAll(prepareNextTurn(lastTurn));
                    if (pending.isEmpty()) {
                        pending = queues.takeSteering();
                    }
                    emit.accept(new AgentEvent.TurnStart());
                }
                batch.addAll(pending);
                ToolDeclarations.declare(transcript, currentTools, batch).forEach(this::addAndAnnounce);

                AssistantMessage message = streamResponse();
                if (message.stopReason() == StopReason.ERROR || message.stopReason() == StopReason.ABORTED) {
                    emit.accept(new AgentEvent.TurnEnd(message, List.of()));
                    return;
                }

                List<ToolResultMessage> results = List.of();
                moreToolCalls = !message.toolCalls().isEmpty();
                if (moreToolCalls) {
                    results = message.stopReason() == StopReason.LENGTH
                            ? tools.failTruncated(message)
                            : tools.runAll(message, currentTools, this::snapshot);
                    results.forEach(result -> add(AgentMessage.of(result)));
                }
                lastTurn = new PrepareNextTurn.Turn(message, results, snapshot(), newMessages);
                emit.accept(new AgentEvent.TurnEnd(message, results));
                pending = queues.takeSteering();
            }
            pending = queues.takeFollowUps();
            if (pending.isEmpty()) {
                return;
            }
        }
    }

    /** Calls the hook and applies its update; returns the messages it wants added. */
    private List<AgentMessage> prepareNextTurn(PrepareNextTurn.Turn turn) {
        PrepareNextTurn.Update update = options.prepareNextTurn().prepare(turn);
        if (update == null) {
            return List.of();
        }
        if (update.messages() != null) {
            transcript.clear();
            transcript.addAll(update.messages());
        }
        if (update.model() != null) {
            model = update.model();
        }
        if (update.thinking() != null) {
            thinking = update.thinking();
        }
        return update.append() == null ? List.of() : update.append();
    }

    /** Streams one assistant response, turning its events into message events. */
    private AssistantMessage streamResponse() {
        if (cancel.isCancelled()) {
            AssistantMessage aborted = failure(StopReason.ABORTED, ToolRunner.ABORTED);
            addAndAnnounce(AgentMessage.of(aborted));
            return aborted;
        }
        List<Message> messages = options.convertToLlm().apply(options.transformContext().apply(List.copyOf(transcript)));
        boolean started = false;
        try (AssistantEventStream stream = options.ai().stream(model, new Context(messages), requestOptions())) {
            for (AssistantEvent event : stream) {
                switch (event) {
                    case AssistantEvent.Start start -> {
                        started = true;
                        emit.accept(new AgentEvent.MessageStart(AgentMessage.of(start.partial())));
                    }
                    case AssistantEvent.Done done -> { }
                    case AssistantEvent.Error error -> { }
                    default -> {
                        if (started) {
                            emit.accept(new AgentEvent.MessageUpdate(AgentMessage.of(event.partial()), event));
                        }
                    }
                }
            }
            AssistantMessage result = stream.result();
            AgentMessage wrapped = AgentMessage.of(result);
            if (!started) {
                emit.accept(new AgentEvent.MessageStart(wrapped));
            }
            add(wrapped);
            emit.accept(new AgentEvent.MessageEnd(wrapped));
            return result;
        }
    }

    private StreamOptions requestOptions() {
        StreamOptions base = options.streamOptions().withThinking(thinking).withCancel(cancel);
        String key = options.apiKeys().apiKey(model.provider());
        return key == null ? base : base.withApiKey(key);
    }

    private AssistantMessage failure(StopReason reason, String errorMessage) {
        return new AssistantMessage(
                List.of(), model.api(), model.provider(), model.id(), Usage.EMPTY, reason, errorMessage, Instant.now());
    }

    private AgentContext snapshot() {
        return new AgentContext(transcript, currentTools);
    }

    private void add(AgentMessage message) {
        transcript.add(message);
        newMessages.add(message);
    }

    private void addAndAnnounce(AgentMessage message) {
        emit.accept(new AgentEvent.MessageStart(message));
        add(message);
        emit.accept(new AgentEvent.MessageEnd(message));
    }
}
