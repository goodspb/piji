package com.goodspb.piji.ai.internal;

import static com.goodspb.piji.ai.internal.AnthropicRequestTest.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.google.genai.types.GenerateContentResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class GoogleEventsTest {

    private final AssistantStream stream = new AssistantStream(GoogleRequestTest.GEMINI_4, CancellationToken.none());
    private final GoogleEvents events = new GoogleEvents(stream, GoogleRequestTest.GEMINI_4);

    private void feed(String... data) {
        for (String item : data) {
            events.accept(GenerateContentResponse.fromJson(item));
        }
    }

    private AssistantMessage run(String... data) {
        feed(data);
        events.finish();
        return stream.result();
    }

    private List<AssistantEvent> drain() {
        var out = new ArrayList<AssistantEvent>();
        stream.forEach(out::add);
        return out;
    }

    private static String parts(String parts) {
        return "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[" + parts + "]}}]}";
    }

    @Test
    void thoughtsThenTextMakeTwoBlocksWithUsage() {
        var message = run(
                parts("{\"text\":\"Let me \",\"thought\":true}"),
                parts("{\"text\":\"think.\",\"thought\":true,\"thoughtSignature\":\"c2ln\"}"),
                parts("{\"text\":\"Hel\"}"),
                parts("{\"text\":\"lo\",\"thoughtSignature\":\"dGV4dA==\"}"),
                """
                {"candidates":[{"content":{"role":"model","parts":[{"text":""}]},"finishReason":"STOP"}],
                 "usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":30,
                  "candidatesTokenCount":20,"thoughtsTokenCount":5,"totalTokenCount":125}}""");

        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(message.content()).containsExactly(
                new ThinkingContent("Let me think.", "c2ln", false),
                new TextContent("Hello", "dGV4dA=="));
        assertThat(message.usage().input()).isEqualTo(70);
        assertThat(message.usage().cacheRead()).isEqualTo(30);
        assertThat(message.usage().output()).isEqualTo(25);
    }

    @Test
    void aLaterChunkWithoutASignatureKeepsTheEarlierOne() {
        var message = run(
                parts("{\"text\":\"a\",\"thoughtSignature\":\"c2ln\"}"),
                parts("{\"text\":\"b\"}"),
                "{\"candidates\":[{\"finishReason\":\"STOP\"}]}");

        assertThat(message.content()).containsExactly(new TextContent("ab", "c2ln"));
    }

    @Test
    void functionCallsAreCompleteToolCalls() {
        var message = run(
                parts("{\"text\":\"Reading.\"}"),
                parts("""
                        {"functionCall":{"id":"call_1","name":"read","args":{"path":"a.txt"}},
                         "thoughtSignature":"c2ln"}"""),
                parts("{\"functionCall\":{\"name\":\"read\",\"args\":{\"path\":\"b.txt\"}}}"),
                "{\"candidates\":[{\"finishReason\":\"STOP\"}]}");

        assertThat(message.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(message.content().getFirst()).isEqualTo(new TextContent("Reading."));
        assertThat(message.toolCalls().get(0)).isEqualTo(
                new ToolCall("call_1", "read", json("{\"path\":\"a.txt\"}"), null, "c2ln"));
        ToolCall second = message.toolCalls().get(1);
        assertThat(second.id()).matches("read_\\d+_\\d+");
        assertThat(second.arguments()).isEqualTo(json("{\"path\":\"b.txt\"}"));
        assertThat(second.thoughtSignature()).isNull();
    }

    @Test
    void aDuplicateCallIdIsReplaced() {
        var message = run(
                parts("{\"functionCall\":{\"id\":\"c\",\"name\":\"read\",\"args\":{}}}"),
                parts("{\"functionCall\":{\"id\":\"c\",\"name\":\"read\",\"args\":{}}}"),
                "{\"candidates\":[{\"finishReason\":\"STOP\"}]}");

        assertThat(message.toolCalls().get(0).id()).isEqualTo("c");
        assertThat(message.toolCalls().get(1).id()).startsWith("read_");
    }

    @Test
    void eventsArriveInBlockOrder() {
        run(parts("{\"text\":\"hm\",\"thought\":true}"),
                parts("{\"text\":\"ok\"}"),
                "{\"candidates\":[{\"finishReason\":\"STOP\"}]}");

        assertThat(drain()).extracting(e -> e.getClass().getSimpleName()).containsExactly(
                "Start", "ThinkingStart", "ThinkingDelta", "ThinkingEnd", "TextStart", "TextDelta", "TextEnd",
                "Done");
    }

    @Test
    void finishReasonsMapToStopReasons() {
        var length = run(parts("{\"text\":\"cut\"}"), "{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\"}]}");

        assertThat(length.stopReason()).isEqualTo(StopReason.LENGTH);
    }

    @Test
    void aSafetyStopIsAnError() {
        var message = run(parts("{\"text\":\"no\"}"), "{\"candidates\":[{\"finishReason\":\"SAFETY\"}]}");

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Provider stopped with: SAFETY");
    }

    @Test
    void aBlockedPromptReportsWhy() {
        feed("""
                {"promptFeedback":{"blockReason":"SAFETY","blockReasonMessage":"Not allowed",
                 "safetyRatings":[{"category":"HARM_CATEGORY_HARASSMENT","probability":"HIGH"}]}}""");

        assertThatThrownBy(events::finish).isInstanceOf(ProviderException.class).hasMessage(
                "Google prompt blocked: SAFETY. Not allowed. Safety rating: HARM_CATEGORY_HARASSMENT (HIGH)");
    }

    @Test
    void aStreamWithoutAFinishReasonFails() {
        feed(parts("{\"text\":\"partial\"}"));

        assertThatThrownBy(events::finish).isInstanceOf(ProviderException.class)
                .hasMessage("Google stream ended without a finish reason after receiving 1 chunk");
    }

    @Test
    void argumentsKeepNullsAndNumbers() {
        var message = run(
                parts("{\"functionCall\":{\"name\":\"f\",\"args\":{\"a\":null,\"b\":12345678901,\"c\":0.1}}}"),
                "{\"candidates\":[{\"finishReason\":\"STOP\"}]}");

        assertThat(message.toolCalls().getFirst().arguments())
                .isEqualTo(json("{\"a\":null,\"b\":12345678901,\"c\":0.1}"));
    }

    @Test
    void anUnknownFinishReasonIsReportedAsSent() {
        var message = run("{\"candidates\":[{\"finishReason\":\"SOMETHING_NEW\"}]}");

        assertThat(message.errorMessage()).isEqualTo("Provider stopped with: SOMETHING_NEW");
    }
}
