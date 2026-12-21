package com.goodspb.piji.ai;

import com.goodspb.piji.ai.internal.Json;
import java.lang.System.Logger.Level;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * The {@link AssistantEventStream} that providers write into.
 *
 * <p>A provider creates one per request, returns it to the caller, and then reports what the model sends
 * through the producer methods ({@link #textStart()}, {@link #textDelta(int, String)}, ...,
 * {@link #done(StopReason)}). This class assembles the message, emits the matching events with immutable
 * snapshots, parses tool call arguments, and hands the events to the consuming thread.
 *
 * <p>Producer contract: producer methods are called from one thread at a time. The first content method
 * emits {@link AssistantEvent.Start}. Exactly one of {@link #done(StopReason)}, {@link #error(StopReason,
 * String)} or {@link #fail(Throwable)} ends the stream; every producer call after that is ignored, so a
 * provider that keeps reading after the consumer closed the stream does no harm.
 *
 * <p>Cancellation: {@link #cancellation()} is cancelled when the caller's token is cancelled or the
 * consumer closes the stream. Providers abort their HTTP request on it and then call {@link #fail(Throwable)}
 * or {@link #error(StopReason, String)} with {@link StopReason#ABORTED}.
 */
public final class AssistantStream implements AssistantEventStream {

    private static final System.Logger LOG = System.getLogger(AssistantStream.class.getName());

    private final Api api;
    private final String provider;
    private final String modelId;
    private final Instant timestamp;
    private final CancellationToken cancel = CancellationToken.create();
    private final CancellationToken.Registration parentRegistration;

    private final BlockingQueue<AssistantEvent> queue = new LinkedBlockingQueue<>();
    private final CompletableFuture<AssistantMessage> result = new CompletableFuture<>();
    private final AtomicBoolean iterated = new AtomicBoolean();
    private volatile AssistantMessage latest;
    private volatile boolean closed;

    // Producer-side state: only the producing thread touches these.
    private final List<Draft> drafts = new ArrayList<>();
    private Usage usage = Usage.EMPTY;
    private boolean started;
    private boolean ended;

    /**
     * Creates a stream for one request to the given model, timestamped now.
     *
     * @param model the model being called
     * @param parent the caller's cancellation token; cancelling it cancels this stream
     */
    public AssistantStream(Model model, CancellationToken parent) {
        this.api = model.api();
        this.provider = model.provider();
        this.modelId = model.id();
        this.timestamp = Instant.now();
        this.latest = snapshot(StopReason.STOP, null);
        this.parentRegistration = parent.onCancel(cancel::cancel);
    }

    /**
     * Returns the token providers abort their work on. It is cancelled by the caller's token or by
     * {@link #close()}; cancelling it does not cancel the caller's token.
     *
     * @return this stream's cancellation token
     */
    public CancellationToken cancellation() {
        return cancel;
    }

    /**
     * Returns whether the request was cancelled.
     *
     * @return {@code true} once cancelled
     */
    public boolean isCancelled() {
        return cancel.isCancelled();
    }

    // ---- producer side -------------------------------------------------------------------------------

    /** Emits {@link AssistantEvent.Start} if it has not been emitted yet. */
    public void start() {
        if (ended || started) {
            return;
        }
        started = true;
        emit(new AssistantEvent.Start(snapshot()));
    }

    /**
     * Opens a text block.
     *
     * @return the block index
     */
    public int textStart() {
        start();
        int index = open(new TextDraft());
        emit(new AssistantEvent.TextStart(index, snapshot()));
        return index;
    }

    /**
     * Appends text to an open text block.
     *
     * @param index the block index from {@link #textStart()}
     * @param delta the text to append
     */
    public void textDelta(int index, String delta) {
        if (ended) {
            return;
        }
        draft(index, TextDraft.class).text.append(delta);
        emit(new AssistantEvent.TextDelta(index, delta, snapshot()));
    }

    /**
     * Sets the provider signature of an open text block, replacing any earlier one. Emits no event.
     *
     * @param index the block index
     * @param signature the opaque signature to send back with the text
     */
    public void textSignature(int index, String signature) {
        if (ended) {
            return;
        }
        draft(index, TextDraft.class).signature = signature;
    }

    /**
     * Closes a text block.
     *
     * @param index the block index
     */
    public void textEnd(int index) {
        if (ended) {
            return;
        }
        var text = (TextContent) draft(index, TextDraft.class).toContent();
        drafts.set(index, new Closed(text));
        emit(new AssistantEvent.TextEnd(index, text.text(), snapshot()));
    }

    /**
     * Opens a thinking block.
     *
     * @return the block index
     */
    public int thinkingStart() {
        start();
        int index = open(new ThinkingDraft());
        emit(new AssistantEvent.ThinkingStart(index, snapshot()));
        return index;
    }

    /**
     * Appends reasoning to an open thinking block.
     *
     * @param index the block index from {@link #thinkingStart()}
     * @param delta the reasoning to append
     */
    public void thinkingDelta(int index, String delta) {
        if (ended) {
            return;
        }
        draft(index, ThinkingDraft.class).text.append(delta);
        emit(new AssistantEvent.ThinkingDelta(index, delta, snapshot()));
    }

    /**
     * Appends to the provider signature of an open thinking block. Emits no event.
     *
     * @param index the block index
     * @param signature the signature fragment
     */
    public void thinkingSignature(int index, String signature) {
        if (ended) {
            return;
        }
        draft(index, ThinkingDraft.class).signature.append(signature);
    }

    /**
     * Closes a thinking block.
     *
     * @param index the block index
     */
    public void thinkingEnd(int index) {
        if (ended) {
            return;
        }
        var thinking = draft(index, ThinkingDraft.class).toContent();
        drafts.set(index, new Closed(thinking));
        emit(new AssistantEvent.ThinkingEnd(index, thinking, snapshot()));
    }

    /**
     * Adds a complete redacted thinking block, emitting its start and end events.
     *
     * @param data the opaque encrypted payload the provider needs back
     * @return the block index
     */
    public int redactedThinking(String data) {
        start();
        var thinking = new ThinkingContent("", data, true);
        int index = open(new Closed(thinking));
        if (!ended) {
            emit(new AssistantEvent.ThinkingStart(index, snapshot()));
            emit(new AssistantEvent.ThinkingEnd(index, thinking, snapshot()));
        }
        return index;
    }

    /**
     * Opens a tool call block.
     *
     * @param id the provider's call id
     * @param name the tool name
     * @return the block index
     */
    public int toolCallStart(String id, String name) {
        start();
        int index = open(new ToolDraft(id, name));
        emit(new AssistantEvent.ToolCallStart(index, snapshot()));
        return index;
    }

    /**
     * Appends a fragment of the JSON arguments to an open tool call.
     *
     * @param index the block index from {@link #toolCallStart(String, String)}
     * @param delta the raw JSON fragment
     */
    public void toolCallDelta(int index, String delta) {
        if (ended) {
            return;
        }
        draft(index, ToolDraft.class).json.append(delta);
        emit(new AssistantEvent.ToolCallDelta(index, delta, snapshot()));
    }

    /**
     * Sets the provider signature of an open tool call, replacing any earlier one. Emits no event.
     *
     * @param index the block index from {@link #toolCallStart(String, String)}
     * @param signature the opaque signature to send back with the call
     */
    public void toolCallSignature(int index, String signature) {
        if (ended) {
            return;
        }
        draft(index, ToolDraft.class).signature = signature;
    }

    /**
     * Closes a tool call and parses its arguments. Invalid JSON does not fail the stream: the call gets
     * empty arguments and an {@link ToolCall#argumentsError()} for the agent to report back.
     *
     * @param index the block index
     */
    public void toolCallEnd(int index) {
        if (ended) {
            return;
        }
        var call = draft(index, ToolDraft.class).parse();
        drafts.set(index, new Closed(call));
        emit(new AssistantEvent.ToolCallEnd(index, call, snapshot()));
    }

    /**
     * Sets the token usage reported so far; the latest value wins.
     *
     * @param usage the usage, cost included
     */
    public void usage(Usage usage) {
        if (!ended) {
            this.usage = usage;
        }
    }

    /**
     * Ends the stream successfully. Blocks still open are closed first, with their end events.
     *
     * @param reason {@link StopReason#STOP}, {@link StopReason#LENGTH} or {@link StopReason#TOOL_USE}
     * @throws IllegalArgumentException if {@code reason} is an error reason
     */
    public void done(StopReason reason) {
        if (reason == StopReason.ERROR || reason == StopReason.ABORTED) {
            throw new IllegalArgumentException("done() needs a success reason, got " + reason);
        }
        if (ended) {
            return;
        }
        start();
        closeOpenBlocks();
        var message = snapshot(reason, null);
        finish(new AssistantEvent.Done(reason, message), message);
    }

    /**
     * Ends the stream with a failure. Open text and thinking are kept as received; tool calls that never
     * ended are dropped, since their arguments are incomplete. No end events are emitted for them.
     *
     * @param reason {@link StopReason#ERROR} or {@link StopReason#ABORTED}
     * @param errorMessage what went wrong
     * @throws IllegalArgumentException if {@code reason} is a success reason
     */
    public void error(StopReason reason, String errorMessage) {
        if (reason != StopReason.ERROR && reason != StopReason.ABORTED) {
            throw new IllegalArgumentException("error() needs ERROR or ABORTED, got " + reason);
        }
        if (ended) {
            return;
        }
        drafts.removeIf(draft -> draft instanceof ToolDraft);
        var message = snapshot(reason, errorMessage);
        finish(new AssistantEvent.Error(reason, message), message);
    }

    /**
     * Ends the stream because of an exception: {@link StopReason#ABORTED} if the request was cancelled,
     * {@link StopReason#ERROR} otherwise.
     *
     * @param failure the exception
     */
    public void fail(Throwable failure) {
        if (isCancelled()) {
            error(StopReason.ABORTED, "Request was aborted");
        } else {
            error(StopReason.ERROR, describe(failure));
        }
    }

    // ---- consumer side -------------------------------------------------------------------------------

    /**
     * Returns an iterator over the events. Its {@code hasNext()} blocks until the next event arrives. If the
     * consuming thread is interrupted, the request is cancelled and a final aborted event ends the iteration.
     *
     * @return the event iterator
     * @throws IllegalStateException if the stream was already iterated
     */
    @Override
    public Iterator<AssistantEvent> iterator() {
        if (!iterated.compareAndSet(false, true)) {
            throw new IllegalStateException("An AssistantEventStream can be iterated only once");
        }
        return new EventIterator();
    }

    @Override
    public AssistantMessage result() {
        try {
            return result.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close();
            return aborted(latest);
        } catch (ExecutionException e) {
            // The future is only ever completed normally.
            throw new IllegalStateException(e.getCause());
        }
    }

    @Override
    public void close() {
        closed = true;
        queue.clear();
        try {
            cancel.cancel();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "A cancellation callback failed while closing the stream", e);
        }
    }

    // ---- internals -----------------------------------------------------------------------------------

    private int open(Draft draft) {
        drafts.add(draft);
        return drafts.size() - 1;
    }

    private <T extends Draft> T draft(int index, Class<T> type) {
        Draft draft = drafts.get(index);
        if (!type.isInstance(draft)) {
            throw new IllegalStateException("Block " + index + " is not an open " + type.getSimpleName());
        }
        return type.cast(draft);
    }

    private void closeOpenBlocks() {
        for (int i = 0; i < drafts.size(); i++) {
            switch (drafts.get(i)) {
                case TextDraft text -> textEnd(i);
                case ThinkingDraft thinking -> thinkingEnd(i);
                case ToolDraft tool -> toolCallEnd(i);
                case Closed closedBlock -> {}
            }
        }
    }

    private void emit(AssistantEvent event) {
        if (ended) {
            return;
        }
        latest = event.partial();
        if (!closed) {
            queue.add(event);
        }
    }

    private void finish(AssistantEvent terminal, AssistantMessage message) {
        emit(terminal);
        ended = true;
        parentRegistration.close();
        result.complete(message);
    }

    private AssistantMessage snapshot() {
        return snapshot(StopReason.STOP, null);
    }

    private AssistantMessage snapshot(StopReason stopReason, @Nullable String errorMessage) {
        var content = new ArrayList<AssistantContent>(drafts.size());
        for (Draft draft : drafts) {
            content.add(draft.toContent());
        }
        return new AssistantMessage(content, api, provider, modelId, usage, stopReason, errorMessage, timestamp);
    }

    private static AssistantMessage aborted(AssistantMessage partial) {
        return new AssistantMessage(
                partial.content(),
                partial.api(),
                partial.provider(),
                partial.model(),
                partial.usage(),
                StopReason.ABORTED,
                "Interrupted while waiting for the response",
                partial.timestamp());
    }

    private static String describe(Throwable failure) {
        String message = failure.getMessage();
        String type = failure.getClass().getSimpleName();
        return message == null || message.isBlank() ? type : type + ": " + message;
    }

    /** Hands events to the consumer, blocking until each arrives. */
    private final class EventIterator implements Iterator<AssistantEvent> {

        private @Nullable AssistantEvent next;
        private boolean finished;

        @Override
        public boolean hasNext() {
            if (next != null) {
                return true;
            }
            if (finished || closed) {
                return false;
            }
            next = take();
            return true;
        }

        @Override
        public AssistantEvent next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            AssistantEvent event = next;
            next = null;
            if (event instanceof AssistantEvent.Done || event instanceof AssistantEvent.Error) {
                finished = true;
            }
            return event;
        }

        private AssistantEvent take() {
            try {
                return queue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                close();
                var message = aborted(latest);
                return new AssistantEvent.Error(StopReason.ABORTED, message);
            }
        }
    }

    /** A content block under construction. Only the producing thread touches drafts. */
    private sealed interface Draft permits TextDraft, ThinkingDraft, ToolDraft, Closed {
        AssistantContent toContent();
    }

    private static final class TextDraft implements Draft {
        private final StringBuilder text = new StringBuilder();
        private @Nullable String signature;

        @Override
        public AssistantContent toContent() {
            return new TextContent(text.toString(), signature);
        }
    }

    private static final class ThinkingDraft implements Draft {
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder signature = new StringBuilder();

        @Override
        public ThinkingContent toContent() {
            return ThinkingContent.of(text.toString(), signature.isEmpty() ? null : signature.toString());
        }
    }

    private static final class ToolDraft implements Draft {
        private final String id;
        private final String name;
        private final StringBuilder json = new StringBuilder();
        private @Nullable String signature;

        private ToolDraft(String id, String name) {
            this.id = id;
            this.name = name;
        }

        /** The partial view: arguments stay empty until the call ends. */
        @Override
        public ToolCall toContent() {
            return new ToolCall(id, name, Json.MAPPER.createObjectNode(), null, signature);
        }

        /** Parses the complete arguments text; called once, when the call ends. */
        private ToolCall parse() {
            var parsed = Json.parseArguments(json.toString());
            return new ToolCall(id, name, parsed.arguments(), parsed.error(), signature);
        }
    }

    private record Closed(AssistantContent content) implements Draft {
        @Override
        public AssistantContent toContent() {
            return content;
        }
    }
}
