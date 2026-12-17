package com.goodspb.piji.examples.minimal;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class MinimalAgentTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void completesOneToolCall() {
        var ai = PijiAi.builder().provider(MinimalAgent.scriptedFaux()).build();
        var output = new ByteArrayOutputStream();

        var transcript = MinimalAgent.run(
                ai, FauxProvider.SCRIPTED, MinimalAgent.DEFAULT_PROMPT, new PrintStream(output, true, StandardCharsets.UTF_8));

        assertThat(transcript).hasSize(4);
        assertThat(transcript.get(0)).isInstanceOf(UserMessage.class);
        assertThat(((AssistantMessage) transcript.get(1)).toolCalls()).hasSize(1);
        var result = (ToolResultMessage) transcript.get(2);
        assertThat(result.isError()).isFalse();
        assertThat(result.content()).containsExactly(new TextContent("6.5"));
        var answer = (AssistantMessage) transcript.get(3);
        assertThat(answer.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(answer.text()).isEqualTo("2.5 + 4 = 6.5.");
        assertThat(output.toString(StandardCharsets.UTF_8)).contains(
                "user: What is 2.5 + 4?", "tool add{\"a\":2.5,\"b\":4} -> 6.5", "assistant: 2.5 + 4 = 6.5.");
    }

    @Test
    void coercesNearMissArguments() {
        var call = ToolCall.of("c1", "add", JSON.createObjectNode().put("a", "1.5").put("b", 2));
        assertThat(MinimalAgent.execute(call).content()).containsExactly(new TextContent("3.5"));
    }

    @Test
    void reportsInvalidArgumentsToTheModel() {
        var call = ToolCall.of("c1", "add", JSON.createObjectNode().put("a", "one"));
        var result = MinimalAgent.execute(call);
        assertThat(result.isError()).isTrue();
        assertThat(result.content()).containsExactly(new TextContent("""
                Validation failed for tool "add":
                  - /a: expected number, got string
                  - /b: required property is missing"""));
    }

    @Test
    void reportsUnknownTools() {
        var result = MinimalAgent.execute(ToolCall.of("c1", "rm", JSON.createObjectNode()));
        assertThat(result.isError()).isTrue();
        assertThat(result.content()).containsExactly(new TextContent("Unknown tool: rm"));
    }

    @Test
    void stopsOnProviderError() {
        var ai = PijiAi.builder().provider(new FauxProvider()).build();
        var transcript = MinimalAgent.run(
                ai, FauxProvider.SCRIPTED, "hi", new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        assertThat(transcript).hasSize(2);
        assertThat(((AssistantMessage) transcript.get(1)).stopReason()).isEqualTo(StopReason.ERROR);
    }
}
