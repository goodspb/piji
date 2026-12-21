package com.goodspb.piji.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class AssistantStreamTest {

    static final Model MODEL = new Model(
            "faux-1", "Faux", "faux", Api.FAUX, "http://localhost:0", false, Set.of(InputType.TEXT), 1000, 100,
            ModelCost.FREE, Map.of());

    private static List<AssistantEvent> drain(AssistantEventStream stream) {
        var events = new ArrayList<AssistantEvent>();
        stream.forEach(events::add);
        return events;
    }

    private static List<String> kinds(List<AssistantEvent> events) {
        return events.stream().map(e -> e.getClass().getSimpleName()).toList();
    }

    @Nested
    class EventSequence {

        @Test
        void textResponseEmitsStartBlockEventsAndDone() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.textStart();
            stream.textDelta(i, "Hel");
            stream.textDelta(i, "lo");
            stream.textEnd(i);
            stream.done(StopReason.STOP);

            var events = drain(stream);

            assertThat(kinds(events)).containsExactly("Start", "TextStart", "TextDelta", "TextDelta", "TextEnd", "Done");
            assertThat(((AssistantEvent.TextDelta) events.get(3)).partial().text()).isEqualTo("Hello");
            assertThat(((AssistantEvent.TextEnd) events.get(4)).text()).isEqualTo("Hello");
            assertThat(stream.result().text()).isEqualTo("Hello");
            assertThat(stream.result().stopReason()).isEqualTo(StopReason.STOP);
            assertThat(stream.result().provider()).isEqualTo("faux");
        }

        @Test
        void partialsAreImmutableSnapshots() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.textStart();
            stream.textDelta(i, "a");
            stream.textDelta(i, "b");
            stream.done(StopReason.STOP);

            var events = drain(stream);

            assertThat(events.get(2).partial().text()).isEqualTo("a");
            assertThat(events.get(3).partial().text()).isEqualTo("ab");
        }

        @Test
        void thinkingKeepsSignature() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.thinkingStart();
            stream.thinkingDelta(i, "hmm");
            stream.thinkingSignature(i, "sig-");
            stream.thinkingSignature(i, "123");
            stream.thinkingEnd(i);
            stream.done(StopReason.STOP);

            var events = drain(stream);

            var end = (AssistantEvent.ThinkingEnd) events.get(3);
            assertThat(end.thinking()).isEqualTo(ThinkingContent.of("hmm", "sig-123"));
        }

        @Test
        void textKeepsTheLastSignature() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.textStart();
            stream.textDelta(i, "hi");
            stream.textSignature(i, "msg_1");
            stream.textSignature(i, "msg_2");
            stream.textEnd(i);
            stream.done(StopReason.STOP);

            drain(stream);

            assertThat(stream.result().content()).containsExactly(new TextContent("hi", "msg_2"));
        }

        @Test
        void toolCallKeepsItsSignature() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.toolCallStart("c1", "read");
            stream.toolCallDelta(i, "{\"path\":\"a\"}");
            stream.toolCallSignature(i, "sig_1");
            stream.toolCallEnd(i);
            stream.done(StopReason.TOOL_USE);

            drain(stream);

            ToolCall call = stream.result().toolCalls().getFirst();
            assertThat(call.thoughtSignature()).isEqualTo("sig_1");
            assertThat(call.arguments().path("path").asString()).isEqualTo("a");
        }

        @Test
        void redactedThinkingIsCompleteAtOnce() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            stream.redactedThinking("opaque");
            stream.done(StopReason.STOP);

            assertThat(kinds(drain(stream))).containsExactly("Start", "ThinkingStart", "ThinkingEnd", "Done");
            assertThat(stream.result().content()).containsExactly(new ThinkingContent("", "opaque", true));
        }

        @Test
        void doneClosesOpenBlocksWithEndEvents() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.textStart();
            stream.textDelta(i, "unfinished");
            stream.done(StopReason.LENGTH);

            assertThat(kinds(drain(stream))).containsExactly("Start", "TextStart", "TextDelta", "TextEnd", "Done");
            assertThat(stream.result().stopReason()).isEqualTo(StopReason.LENGTH);
        }

        @Test
        void usageIsCarriedIntoTheFinalMessage() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            stream.usage(Usage.of(10, 5, 0, 0, ModelCost.FREE));
            stream.done(StopReason.STOP);

            assertThat(stream.result().usage().totalTokens()).isEqualTo(15);
        }
    }

    @Nested
    class ToolCalls {

        @Test
        void argumentsAreParsedAtEnd() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.toolCallStart("call_1", "read");
            stream.toolCallDelta(i, "{\"path\":");
            stream.toolCallDelta(i, "\"a.txt\"}");
            stream.toolCallEnd(i);
            stream.done(StopReason.TOOL_USE);

            var events = drain(stream);

            var delta = (AssistantEvent.ToolCallDelta) events.get(2);
            assertThat(((ToolCall) delta.partial().content().get(0)).arguments().isEmpty()).isTrue();
            var call = ((AssistantEvent.ToolCallEnd) events.get(4)).call();
            assertThat(call.id()).isEqualTo("call_1");
            assertThat(call.arguments().get("path").asString()).isEqualTo("a.txt");
            assertThat(call.argumentsError()).isNull();
            assertThat(stream.result().toolCalls()).containsExactly(call);
        }

        @Test
        void invalidJsonBecomesArgumentsErrorNotStreamError() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.toolCallStart("call_1", "read");
            stream.toolCallDelta(i, "{\"path\": ");
            stream.toolCallEnd(i);
            stream.done(StopReason.TOOL_USE);

            var call = stream.result().toolCalls().get(0);

            assertThat(stream.result().stopReason()).isEqualTo(StopReason.TOOL_USE);
            assertThat(call.arguments().isEmpty()).isTrue();
            assertThat(call.argumentsError()).contains("Invalid tool call arguments").contains("{\"path\": ");
        }

        @Test
        void nonObjectJsonIsRejected() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.toolCallStart("call_1", "read");
            stream.toolCallDelta(i, "[1,2]");
            stream.done(StopReason.TOOL_USE);

            assertThat(stream.result().toolCalls().get(0).argumentsError()).contains("expected a JSON object");
        }

        @Test
        void emptyArgumentsAreAnEmptyObject() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            stream.toolCallEnd(stream.toolCallStart("call_1", "ls"));
            stream.done(StopReason.TOOL_USE);

            var call = stream.result().toolCalls().get(0);
            assertThat(call.arguments().isEmpty()).isTrue();
            assertThat(call.argumentsError()).isNull();
        }
    }

    @Nested
    class Errors {

        @Test
        void errorKeepsTextButDropsUnfinishedToolCalls() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int t = stream.textStart();
            stream.textDelta(t, "partial answer");
            int c = stream.toolCallStart("call_1", "read");
            stream.toolCallDelta(c, "{\"pa");
            stream.error(StopReason.ERROR, "connection reset");

            var events = drain(stream);
            var message = stream.result();

            assertThat(events.get(events.size() - 1)).isInstanceOf(AssistantEvent.Error.class);
            assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
            assertThat(message.errorMessage()).isEqualTo("connection reset");
            assertThat(message.content()).containsExactly(new TextContent("partial answer"));
        }

        @Test
        void errorBeforeAnythingHasNoStartEvent() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            stream.error(StopReason.ERROR, "401 Unauthorized");

            assertThat(kinds(drain(stream))).containsExactly("Error");
        }

        @Test
        void failMapsExceptionToErrorOrAborted() {
            var failed = new AssistantStream(MODEL, CancellationToken.none());
            failed.fail(new java.io.IOException("timeout"));
            assertThat(failed.result().stopReason()).isEqualTo(StopReason.ERROR);
            assertThat(failed.result().errorMessage()).isEqualTo("IOException: timeout");

            var token = CancellationToken.create();
            var cancelled = new AssistantStream(MODEL, token);
            token.cancel();
            cancelled.fail(new java.io.IOException("closed"));
            assertThat(cancelled.result().stopReason()).isEqualTo(StopReason.ABORTED);
        }

        @Test
        void callsAfterTheEndAreIgnored() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            int i = stream.textStart();
            stream.done(StopReason.STOP);
            stream.textDelta(i, "late");
            stream.error(StopReason.ERROR, "late");
            stream.done(StopReason.STOP);

            assertThat(kinds(drain(stream))).containsExactly("Start", "TextStart", "TextEnd", "Done");
            assertThat(stream.result().stopReason()).isEqualTo(StopReason.STOP);
        }

        @Test
        void wrongReasonIsAProgrammingError() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());

            assertThatThrownBy(() -> stream.done(StopReason.ERROR)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> stream.error(StopReason.STOP, "x")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    class Consumption {

        @Test
        void consumerBlocksUntilProducerThreadEmits() throws Exception {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            var firstRead = new CountDownLatch(1);
            Thread.ofVirtual().start(() -> {
                int i = stream.textStart();
                awaitQuietly(firstRead);
                stream.textDelta(i, "late");
                stream.done(StopReason.STOP);
            });

            var events = new ArrayList<AssistantEvent>();
            for (AssistantEvent event : stream) {
                events.add(event);
                firstRead.countDown();
            }

            assertThat(kinds(events)).containsExactly("Start", "TextStart", "TextDelta", "TextEnd", "Done");
        }

        @Test
        void resultWorksWithoutIterating() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            Thread.ofVirtual().start(() -> {
                stream.textDelta(stream.textStart(), "hi");
                stream.done(StopReason.STOP);
            });

            assertThat(stream.result().text()).isEqualTo("hi");
        }

        @Test
        void streamCanBeIteratedOnlyOnce() {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            stream.done(StopReason.STOP);
            stream.iterator();

            assertThatThrownBy(stream::iterator).isInstanceOf(IllegalStateException.class);
        }

        @Test
        void closeCancelsTheStreamButNotTheCallersToken() {
            var parent = CancellationToken.create();
            var stream = new AssistantStream(MODEL, parent);

            stream.close();

            assertThat(stream.isCancelled()).isTrue();
            assertThat(parent.isCancelled()).isFalse();
            assertThat(stream.iterator().hasNext()).isFalse();
        }

        @Test
        void cancellingTheCallersTokenCancelsTheStream() {
            var parent = CancellationToken.create();
            var stream = new AssistantStream(MODEL, parent);

            parent.cancel();

            assertThat(stream.cancellation().isCancelled()).isTrue();
        }

        @Test
        void interruptedResultReturnsAbortedPartial() throws Exception {
            var stream = new AssistantStream(MODEL, CancellationToken.none());
            stream.textDelta(stream.textStart(), "so far");
            var result = new java.util.concurrent.atomic.AtomicReference<AssistantMessage>();
            var waiter = Thread.ofVirtual().start(() -> result.set(stream.result()));

            Thread.sleep(Duration.ofMillis(50));
            waiter.interrupt();
            waiter.join(Duration.ofSeconds(5));

            assertThat(result.get().stopReason()).isEqualTo(StopReason.ABORTED);
            assertThat(result.get().text()).isEqualTo("so far");
            assertThat(stream.isCancelled()).isTrue();
        }

        private static void awaitQuietly(CountDownLatch latch) {
            try {
                latch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
