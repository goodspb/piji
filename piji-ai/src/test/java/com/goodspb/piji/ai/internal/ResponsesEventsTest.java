package com.goodspb.piji.ai.internal;

import static com.goodspb.piji.ai.internal.AnthropicRequestTest.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.openai.core.ObjectMappers;
import com.openai.models.responses.ResponseStreamEvent;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ResponsesEventsTest {

    private static final String COMPLETED = """
            {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":100,
             "input_tokens_details":{"cached_tokens":30},"output_tokens":20,
             "output_tokens_details":{"reasoning_tokens":5},"total_tokens":120}}}""";

    private final AssistantStream stream = new AssistantStream(ResponsesRequestTest.GPT, CancellationToken.none());
    private final ResponsesEvents events = new ResponsesEvents(stream, ResponsesRequestTest.GPT);

    private void feed(String... data) {
        for (String item : data) {
            try {
                events.accept(ObjectMappers.jsonMapper().readValue(item, ResponseStreamEvent.class));
            } catch (JsonProcessingException e) {
                throw new AssertionError(e);
            }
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

    @Test
    void reasoningTextAndUsageMakeOneMessage() {
        var message = run(
                "{\"type\":\"response.created\",\"response\":{\"id\":\"resp_1\"}}",
                "{\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"type\":\"reasoning\",\"id\":\"rs_1\"}}",
                "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"delta\":\"Plan\"}",
                "{\"type\":\"response.reasoning_summary_part.done\",\"output_index\":0}",
                "{\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"delta\":\"Act\"}",
                "{\"type\":\"response.reasoning_summary_part.done\",\"output_index\":0}",
                """
                {"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs_1",
                 "summary":[{"type":"summary_text","text":"Plan"},{"type":"summary_text","text":"Act"}],
                 "encrypted_content":"enc"}}""",
                """
                {"type":"response.output_item.added","output_index":1,"item":{"type":"message","id":"msg_1",
                 "role":"assistant","content":[]}}""",
                "{\"type\":\"response.output_text.delta\",\"output_index\":1,\"delta\":\"Hel\"}",
                "{\"type\":\"response.output_text.delta\",\"output_index\":1,\"delta\":\"lo\"}",
                """
                {"type":"response.output_item.done","output_index":1,"item":{"type":"message","id":"msg_1",
                 "phase":"final_answer","content":[{"type":"output_text","text":"Hello","annotations":[]}]}}""",
                COMPLETED);

        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        var thinking = (ThinkingContent) message.content().get(0);
        assertThat(thinking.thinking()).isEqualTo("Plan\n\nAct");
        assertThat(json(thinking.signature())).isEqualTo(json("""
                {"type":"reasoning","id":"rs_1",
                 "summary":[{"type":"summary_text","text":"Plan"},{"type":"summary_text","text":"Act"}],
                 "encrypted_content":"enc"}"""));
        assertThat(message.content().get(1)).isEqualTo(
                new TextContent("Hello", new TextSignature("msg_1", TextSignature.FINAL_ANSWER).encode()));
        assertThat(message.usage().input()).isEqualTo(70);
        assertThat(message.usage().cacheRead()).isEqualTo(30);
        assertThat(message.usage().output()).isEqualTo(20);
    }

    @Test
    void functionCallsStreamTheirArgumentsAndEndTheTurnWithToolUse() {
        var message = run(
                """
                {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call",
                 "id":"fc_1","call_id":"call_1","name":"read","arguments":""}}""",
                "{\"type\":\"response.function_call_arguments.delta\",\"output_index\":0,\"delta\":\"{\\\"pa\"}",
                "{\"type\":\"response.function_call_arguments.delta\",\"output_index\":0,\"delta\":\"th\\\":\"}",
                """
                {"type":"response.function_call_arguments.done","output_index":0,
                 "arguments":"{\\"path\\":\\"a.txt\\"}"}""",
                """
                {"type":"response.output_item.done","output_index":0,"item":{"type":"function_call",
                 "id":"fc_1","call_id":"call_1","name":"read","arguments":"{\\"path\\":\\"a.txt\\"}"}}""",
                COMPLETED);

        assertThat(message.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(message.content()).containsExactly(
                new ToolCall("call_1|fc_1", "read", json("{\"path\":\"a.txt\"}"), null));
    }

    @Test
    void finalItemTextCompletesABlockThatGotNoDeltas() {
        var message = run(
                """
                {"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"msg_9",
                 "content":[{"type":"refusal","refusal":"I can't help with that."}]}}""",
                COMPLETED);

        assertThat(message.content()).containsExactly(
                new TextContent("I can't help with that.", new TextSignature("msg_9", null).encode()));
        assertThat(kindsOf(drain())).containsExactly("Start", "TextStart", "TextDelta", "TextEnd", "Done");
    }

    @Test
    void runningOutOfOutputTokensIsLength() {
        var message = run(
                "{\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\","
                        + "\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}");

        assertThat(message.stopReason()).isEqualTo(StopReason.LENGTH);
    }

    @Test
    void otherIncompleteResponsesAreErrorsWithTheirReason() {
        var message = run(
                "{\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\","
                        + "\"incomplete_details\":{\"reason\":\"content_filter\"}}}");

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Response incomplete: content_filter");
    }

    @Test
    void errorAndFailedEventsThrow() {
        assertThatThrownBy(() -> feed("{\"type\":\"error\",\"code\":\"rate_limit\",\"message\":\"Slow down\"}"))
                .isInstanceOf(ProviderException.class).hasMessage("Error Code rate_limit: Slow down");
        assertThatThrownBy(() -> feed("{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\","
                + "\"error\":{\"code\":\"server_error\",\"message\":\"Oops\"}}}"))
                .isInstanceOf(ProviderException.class).hasMessage("server_error: Oops");
        assertThatThrownBy(() -> feed("{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\"}}"))
                .isInstanceOf(ProviderException.class).hasMessage("Unknown error (no error details in response)");
    }

    @Test
    void aStreamWithoutATerminalEventFails() {
        feed("{\"type\":\"response.created\",\"response\":{\"id\":\"resp_1\"}}");

        assertThatThrownBy(events::finish).isInstanceOf(ProviderException.class)
                .hasMessageContaining("before a terminal response event");
    }

    @Test
    void anUnfinishedToolCallFailsTheTurn() {
        feed("""
                {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call",
                 "id":"fc_1","call_id":"call_1","name":"read","arguments":"{}"}}""",
                COMPLETED);

        assertThatThrownBy(events::finish).isInstanceOf(ProviderException.class)
                .hasMessage("OpenAI Responses stream completed with an unfinished tool call: read (call_1|fc_1)");
    }

    private static List<String> kindsOf(List<AssistantEvent> list) {
        return list.stream().map(e -> e.getClass().getSimpleName()).toList();
    }
}
