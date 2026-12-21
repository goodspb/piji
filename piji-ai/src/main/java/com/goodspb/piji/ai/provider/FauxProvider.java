package com.goodspb.piji.ai.provider;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.internal.Json;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/**
 * An in-process provider for tests and demos. It sends no network requests.
 *
 * <p>Each request takes the next queued {@link Response} and streams the message it produces, cut into
 * chunks like a real provider would. A response is either a ready message or a function of the request
 * context, which lets a test answer differently once it sees tool results. With an empty queue, the
 * {@link #ECHO} model replies with the text of the last user message; any other model fails with
 * {@code "No more faux responses queued"}.
 *
 * <p>Chunking uses a seeded random generator, so a given script always produces the same events. Token
 * usage is estimated at four characters per token.
 */
public final class FauxProvider implements ApiProvider {

    /** The provider id of the faux models. */
    public static final String PROVIDER = "faux";

    /** A model that replies with the queued responses. */
    public static final Model SCRIPTED = model("faux-1", "Faux (scripted)");

    /** A model that echoes the last user message when no response is queued. */
    public static final Model ECHO = model("echo", "Faux (echo)");

    private static final int CHARS_PER_TOKEN = 4;
    private static final String ABORTED = "Request was aborted";
    private static final AtomicLong CALL_IDS = new AtomicLong();

    private final Options options;
    private final Random random;
    private final Queue<Response> responses = new ConcurrentLinkedQueue<>();
    private final AtomicInteger callCount = new AtomicInteger();

    /** Creates a provider with the {@link Options#DEFAULT default options}. */
    public FauxProvider() {
        this(Options.DEFAULT);
    }

    /**
     * Creates a provider.
     *
     * @param options chunking and pacing options
     */
    public FauxProvider(Options options) {
        this.options = options;
        this.random = new Random(options.seed());
    }

    /**
     * Produces the message for one request.
     */
    @FunctionalInterface
    public interface Response {
        /**
         * Builds the reply. Only the content, stop reason and error message of the result are used; the
         * stream fills in the model, usage and timestamp.
         *
         * @param context the transcript of the request
         * @param model the requested model
         * @return the reply to stream
         */
        AssistantMessage respond(Context context, Model model);
    }

    /**
     * Chunking and pacing options.
     *
     * @param minTokens the smallest chunk, in tokens of four characters
     * @param maxTokens the largest chunk, in tokens
     * @param seed the seed of the chunk size generator
     * @param chunkDelay the pause before each chunk; zero for none
     */
    public record Options(int minTokens, int maxTokens, long seed, Duration chunkDelay) {

        /** Chunks of three to five tokens, no delay. */
        public static final Options DEFAULT = new Options(3, 5, 0, Duration.ZERO);

        /**
         * Validates the options.
         *
         * @param minTokens the smallest chunk
         * @param maxTokens the largest chunk
         * @param seed the generator seed
         * @param chunkDelay the pause before each chunk
         * @throws IllegalArgumentException if the chunk sizes are not {@code 1 <= min <= max}
         */
        public Options {
            if (minTokens < 1 || maxTokens < minTokens) {
                throw new IllegalArgumentException("Need 1 <= minTokens <= maxTokens, got " + minTokens + ".." + maxTokens);
            }
        }
    }

    // ---- scripting ------------------------------------------------------------------------------------

    /**
     * Queues ready replies, one per future request.
     *
     * @param messages the replies, in order
     * @return this provider
     */
    public FauxProvider enqueue(AssistantMessage... messages) {
        for (AssistantMessage message : messages) {
            responses.add((context, model) -> message);
        }
        return this;
    }

    /**
     * Queues reply functions, one per future request.
     *
     * @param steps the reply functions, in order
     * @return this provider
     */
    public FauxProvider enqueue(Response... steps) {
        responses.addAll(List.of(steps));
        return this;
    }

    /**
     * Returns how many queued responses are left.
     *
     * @return the number of pending responses
     */
    public int pendingResponses() {
        return responses.size();
    }

    /**
     * Returns how many requests this provider has received.
     *
     * @return the request count
     */
    public int callCount() {
        return callCount.get();
    }

    /**
     * Builds a reply from content blocks. The stop reason is {@link StopReason#TOOL_USE} if a block is a
     * tool call, {@link StopReason#STOP} otherwise.
     *
     * @param blocks the reply content
     * @return the reply
     */
    public static AssistantMessage reply(AssistantContent... blocks) {
        boolean usesTools = false;
        for (AssistantContent block : blocks) {
            usesTools |= block instanceof ToolCall;
        }
        return reply(usesTools ? StopReason.TOOL_USE : StopReason.STOP, blocks);
    }

    /**
     * Builds a reply with an explicit stop reason, such as {@link StopReason#LENGTH}.
     *
     * @param stopReason the stop reason
     * @param blocks the reply content
     * @return the reply
     */
    public static AssistantMessage reply(StopReason stopReason, AssistantContent... blocks) {
        return message(List.of(blocks), stopReason, null);
    }

    /**
     * Builds a text-only reply.
     *
     * @param text the reply text
     * @return the reply
     */
    public static AssistantMessage text(String text) {
        return reply(new TextContent(text));
    }

    /**
     * Builds a failed reply; the stream ends with an error event after any given content.
     *
     * @param stopReason {@link StopReason#ERROR} or {@link StopReason#ABORTED}
     * @param errorMessage the error message
     * @param blocks content streamed before the failure
     * @return the reply
     */
    public static AssistantMessage failure(StopReason stopReason, String errorMessage, AssistantContent... blocks) {
        return message(List.of(blocks), stopReason, errorMessage);
    }

    /**
     * Builds a tool call with a generated id.
     *
     * @param name the tool name
     * @param arguments the arguments
     * @return the tool call
     */
    public static ToolCall toolCall(String name, ObjectNode arguments) {
        return ToolCall.of("faux_call_" + CALL_IDS.incrementAndGet(), name, arguments);
    }

    // ---- streaming ------------------------------------------------------------------------------------

    @Override
    public Api api() {
        return Api.FAUX;
    }

    @Override
    public AssistantEventStream stream(Model model, Context context, StreamOptions streamOptions) {
        var stream = new AssistantStream(model, streamOptions.cancel());
        int call = callCount.incrementAndGet();
        @Nullable Response step = responses.poll();
        if (step == null && ECHO.id().equals(model.id())) {
            step = FauxProvider::echo;
        }
        Response chosen = step;
        Thread.ofVirtual().name("piji-faux-" + call).start(() -> run(stream, chosen, model, context));
        return stream;
    }

    private void run(AssistantStream stream, @Nullable Response step, Model model, Context context) {
        try {
            if (stream.isCancelled()) {
                stream.error(StopReason.ABORTED, ABORTED);
            } else if (step == null) {
                stream.error(StopReason.ERROR, "No more faux responses queued");
            } else {
                play(stream, step.respond(context, model), model, context);
            }
        } catch (RuntimeException e) {
            stream.fail(e);
        }
    }

    private void play(AssistantStream stream, AssistantMessage reply, Model model, Context context) {
        // Cancellation wakes up a pending chunk delay at once.
        var wakeUp = new CountDownLatch(1);
        var registration = stream.cancellation().onCancel(wakeUp::countDown);
        try {
            stream.start();
            for (AssistantContent block : reply.content()) {
                if (!playBlock(stream, block, wakeUp)) {
                    stream.error(StopReason.ABORTED, ABORTED);
                    return;
                }
            }
        } finally {
            registration.close();
        }
        stream.usage(estimateUsage(context, reply, model));
        switch (reply.stopReason()) {
            case ERROR, ABORTED -> {
                String error = reply.errorMessage();
                stream.error(reply.stopReason(), error == null ? "Faux failure" : error);
            }
            default -> stream.done(reply.stopReason());
        }
    }

    /** Streams one block; returns {@code false} if the request was cancelled meanwhile. */
    private boolean playBlock(AssistantStream stream, AssistantContent block, CountDownLatch wakeUp) {
        switch (block) {
            case TextContent text -> {
                int index = stream.textStart();
                for (String chunk : chunks(text.text())) {
                    if (!pause(stream, wakeUp)) {
                        return false;
                    }
                    stream.textDelta(index, chunk);
                }
                String signature = text.signature();
                if (signature != null) {
                    stream.textSignature(index, signature);
                }
                stream.textEnd(index);
            }
            case ThinkingContent thinking when thinking.redacted() -> {
                String data = thinking.signature();
                stream.redactedThinking(data == null ? "" : data);
            }
            case ThinkingContent thinking -> {
                int index = stream.thinkingStart();
                for (String chunk : chunks(thinking.thinking())) {
                    if (!pause(stream, wakeUp)) {
                        return false;
                    }
                    stream.thinkingDelta(index, chunk);
                }
                String signature = thinking.signature();
                if (signature != null) {
                    stream.thinkingSignature(index, signature);
                }
                stream.thinkingEnd(index);
            }
            case ToolCall call -> {
                int index = stream.toolCallStart(call.id(), call.name());
                for (String chunk : chunks(Json.MAPPER.writeValueAsString(call.arguments()))) {
                    if (!pause(stream, wakeUp)) {
                        return false;
                    }
                    stream.toolCallDelta(index, chunk);
                }
                String signature = call.thoughtSignature();
                if (signature != null) {
                    stream.toolCallSignature(index, signature);
                }
                stream.toolCallEnd(index);
            }
        }
        return !stream.isCancelled();
    }

    /** Waits the configured delay; returns {@code false} if the request was cancelled. */
    private boolean pause(AssistantStream stream, CountDownLatch wakeUp) {
        Duration delay = options.chunkDelay();
        if (!delay.isZero() && !stream.isCancelled()) {
            try {
                wakeUp.await(delay.toNanos(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stream.cancellation().cancel();
            }
        }
        return !stream.isCancelled();
    }

    private List<String> chunks(String text) {
        var chunks = new ArrayList<String>();
        int start = 0;
        while (start < text.length()) {
            int tokens = options.minTokens() + random.nextInt(options.maxTokens() - options.minTokens() + 1);
            int end = Math.min(text.length(), start + tokens * CHARS_PER_TOKEN);
            chunks.add(text.substring(start, end));
            start = end;
        }
        return chunks;
    }

    // ---- echo and usage -------------------------------------------------------------------------------

    private static AssistantMessage echo(Context context, Model model) {
        List<Message> messages = context.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage user) {
                return text(userText(user.content()));
            }
        }
        return text("");
    }

    private static Usage estimateUsage(Context context, AssistantMessage reply, Model model) {
        long promptChars = 0;
        for (Message message : context.messages()) {
            promptChars += messageText(message).length();
        }
        long outputChars = messageText(reply).length();
        return Usage.of(tokens(promptChars), tokens(outputChars), 0, 0, model.cost());
    }

    private static long tokens(long chars) {
        return (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }

    private static String messageText(Message message) {
        return switch (message) {
            case SystemMessage system -> Transcripts.systemText(system);
            case UserMessage user -> userText(user.content());
            case ToolResultMessage result -> userText(result.content());
            case AssistantMessage assistant -> {
                var parts = new ArrayList<String>();
                for (AssistantContent block : assistant.content()) {
                    parts.add(switch (block) {
                        case TextContent text -> text.text();
                        case ThinkingContent thinking -> thinking.thinking();
                        case ToolCall call -> call.name() + Json.MAPPER.writeValueAsString(call.arguments());
                    });
                }
                yield String.join("\n", parts);
            }
        };
    }

    private static String userText(List<UserContent> content) {
        var parts = new ArrayList<String>();
        for (UserContent block : content) {
            if (block instanceof TextContent text) {
                parts.add(text.text());
            }
        }
        return String.join("\n", parts);
    }

    private static AssistantMessage message(
            List<AssistantContent> content, StopReason stopReason, @Nullable String errorMessage) {
        return new AssistantMessage(
                content, Api.FAUX, PROVIDER, SCRIPTED.id(), Usage.EMPTY, stopReason, errorMessage, Instant.EPOCH);
    }

    private static Model model(String id, String name) {
        return new Model(
                id,
                name,
                PROVIDER,
                Api.FAUX,
                "http://localhost:0",
                true,
                Set.of(InputType.TEXT, InputType.IMAGE),
                128_000,
                16_384,
                ModelCost.FREE,
                Map.of());
    }
}
