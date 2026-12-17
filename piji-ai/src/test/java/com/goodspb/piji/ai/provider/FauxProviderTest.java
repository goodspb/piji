package com.goodspb.piji.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

@Timeout(10)
class FauxProviderTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final StreamOptions OPTIONS = StreamOptions.defaults();

    private static Context ask(String text) {
        return Context.of(null, List.of(), List.of(UserMessage.of(text)));
    }

    private static List<AssistantEvent> drain(AssistantEventStream stream) {
        var events = new ArrayList<AssistantEvent>();
        stream.forEach(events::add);
        return events;
    }

    private static List<String> textDeltas(List<AssistantEvent> events) {
        return events.stream()
                .filter(AssistantEvent.TextDelta.class::isInstance)
                .map(e -> ((AssistantEvent.TextDelta) e).delta())
                .toList();
    }

    @Test
    void streamsScriptedTextInChunks() {
        String text = "The quick brown fox jumps over the lazy dog, again and again and again.";
        var faux = new FauxProvider().enqueue(FauxProvider.text(text));

        var stream = faux.stream(FauxProvider.SCRIPTED, ask("hi"), OPTIONS);
        var deltas = textDeltas(drain(stream));

        assertThat(deltas).hasSizeGreaterThan(1);
        assertThat(deltas).allSatisfy(d -> assertThat(d.length()).isBetween(1, 20));
        assertThat(String.join("", deltas)).isEqualTo(text);
        assertThat(stream.result().text()).isEqualTo(text);
        assertThat(stream.result().stopReason()).isEqualTo(StopReason.STOP);
        assertThat(stream.result().model()).isEqualTo("faux-1");
    }

    @Test
    void sameSeedGivesSameChunks() {
        String text = "x".repeat(200);
        var first = new FauxProvider().enqueue(FauxProvider.text(text));
        var second = new FauxProvider().enqueue(FauxProvider.text(text));

        assertThat(textDeltas(drain(first.stream(FauxProvider.SCRIPTED, ask("a"), OPTIONS))))
                .isEqualTo(textDeltas(drain(second.stream(FauxProvider.SCRIPTED, ask("a"), OPTIONS))));
    }

    @Test
    void toolCallArgumentsRoundTrip() {
        var args = JSON.createObjectNode().put("path", "src/Main.java").put("limit", 20);
        var call = FauxProvider.toolCall("read", args);
        var faux = new FauxProvider().enqueue(FauxProvider.reply(new TextContent("Reading."), call));

        var message = faux.stream(FauxProvider.SCRIPTED, ask("read it"), OPTIONS).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(message.toolCalls()).singleElement().satisfies(c -> {
            assertThat(c.id()).isEqualTo(call.id());
            assertThat(c.arguments()).isEqualTo(args);
            assertThat(c.argumentsError()).isNull();
        });
    }

    @Test
    void responseFunctionSeesTheContext() {
        var faux = new FauxProvider().enqueue((context, model) -> {
            var last = context.messages().get(context.messages().size() - 1);
            return FauxProvider.text(last instanceof ToolResultMessage ? "got the result" : "no result yet");
        });
        var result = new ToolResultMessage("c1", "read", List.of(new TextContent("42")), null, false, Instant.EPOCH);

        var message = faux.stream(FauxProvider.SCRIPTED, Context.of(null, List.of(), List.of(result)), OPTIONS)
                .result();

        assertThat(message.text()).isEqualTo("got the result");
    }

    @Test
    void emptyQueueFailsForScriptedModel() {
        var faux = new FauxProvider();

        var events = drain(faux.stream(FauxProvider.SCRIPTED, ask("hi"), OPTIONS));

        assertThat(events).singleElement().isInstanceOf(AssistantEvent.Error.class);
        assertThat(events.get(0).partial().errorMessage()).isEqualTo("No more faux responses queued");
    }

    @Test
    void echoModelRepeatsLastUserMessage() {
        var faux = new FauxProvider();
        var context = Context.of(
                "system", List.of(), List.of(UserMessage.of("first"), FauxProvider.text("ok"), UserMessage.of("hi there")));

        var message = faux.stream(FauxProvider.ECHO, context, OPTIONS).result();

        assertThat(message.text()).isEqualTo("hi there");
        assertThat(message.model()).isEqualTo("echo");
    }

    @Test
    void queuedResponseTakesPriorityOverEcho() {
        var faux = new FauxProvider().enqueue(FauxProvider.text("scripted"));

        assertThat(faux.stream(FauxProvider.ECHO, ask("hi"), OPTIONS).result().text()).isEqualTo("scripted");
        assertThat(faux.stream(FauxProvider.ECHO, ask("hi"), OPTIONS).result().text()).isEqualTo("hi");
    }

    @Test
    void failureReplyKeepsContentAndEndsWithError() {
        var faux = new FauxProvider()
                .enqueue(FauxProvider.failure(StopReason.ERROR, "overloaded", new TextContent("partial")));

        var events = drain(faux.stream(FauxProvider.SCRIPTED, ask("hi"), OPTIONS));
        var last = events.get(events.size() - 1);

        assertThat(last).isInstanceOf(AssistantEvent.Error.class);
        assertThat(last.partial().errorMessage()).isEqualTo("overloaded");
        assertThat(last.partial().text()).isEqualTo("partial");
    }

    @Test
    void cancellationAbortsAPacedStream() {
        var faux = new FauxProvider(new FauxProvider.Options(1, 1, 0, Duration.ofSeconds(1)))
                .enqueue(FauxProvider.text("a".repeat(100)));
        var cancel = CancellationToken.create();
        var stream = faux.stream(FauxProvider.SCRIPTED, ask("hi"), OPTIONS.withCancel(cancel));

        cancel.cancel();
        long start = System.nanoTime();
        var message = stream.result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ABORTED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(900));
    }

    @Test
    void estimatesUsageAtFourCharactersPerToken() {
        var faux = new FauxProvider().enqueue(FauxProvider.text("12345678"));

        var usage = faux.stream(FauxProvider.SCRIPTED, ask("123456789"), OPTIONS).result().usage();

        assertThat(usage.input()).isEqualTo(3);
        assertThat(usage.output()).isEqualTo(2);
        assertThat(usage.totalTokens()).isEqualTo(5);
    }

    @Test
    void thinkingKeepsSignatureAndRedactedThinkingPassesThrough() {
        var faux = new FauxProvider().enqueue(FauxProvider.reply(
                ThinkingContent.of("let me think", "sig"), new ThinkingContent("", "opaque", true),
                new TextContent("answer")));

        var message = faux.stream(FauxProvider.SCRIPTED, ask("hi"), OPTIONS).result();

        assertThat(message.content()).containsExactly(
                ThinkingContent.of("let me think", "sig"), new ThinkingContent("", "opaque", true),
                new TextContent("answer"));
    }

    @Test
    void countsCallsAndPendingResponses() {
        var faux = new FauxProvider().enqueue(FauxProvider.text("one"), FauxProvider.text("two"));

        faux.stream(FauxProvider.SCRIPTED, ask("a"), OPTIONS).result();

        assertThat(faux.callCount()).isEqualTo(1);
        assertThat(faux.pendingResponses()).isEqualTo(1);
    }
}
