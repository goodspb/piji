package com.goodspb.piji.ai.internal;

import static com.goodspb.piji.ai.internal.AnthropicRequestTest.MODEL;
import static com.goodspb.piji.ai.internal.AnthropicRequestTest.assistant;
import static com.goodspb.piji.ai.internal.AnthropicRequestTest.assistantFrom;
import static com.goodspb.piji.ai.internal.AnthropicRequestTest.json;
import static com.goodspb.piji.ai.internal.AnthropicRequestTest.result;
import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

class MessageTransformTest {

    private static final UnaryOperator<String> UPPER = String::toUpperCase;

    private static List<Message> apply(Message... messages) {
        return MessageTransform.apply(List.of(messages), MODEL, UPPER);
    }

    @Test
    void sameModelThinkingIsKeptAndEmptyUnsignedThinkingDropped() {
        var message = assistant(StopReason.STOP,
                ThinkingContent.of("plan", null),
                ThinkingContent.of(" ", null),
                ThinkingContent.of("", "sig"),
                new TextContent("done"));

        var out = (AssistantMessage) apply(UserMessage.of("Hi"), message).get(1);

        assertThat(out.content()).containsExactly(
                ThinkingContent.of("plan", null), ThinkingContent.of("", "sig"), new TextContent("done"));
    }

    @Test
    void thinkingFromAnotherModelIsDropped() {
        var message = assistantFrom("anthropic", "claude-other", StopReason.STOP,
                ThinkingContent.of("plan", "sig"), new TextContent("done"));

        var out = (AssistantMessage) apply(UserMessage.of("Hi"), message).get(1);

        assertThat(out.content()).containsExactly(new TextContent("done"));
    }

    @Test
    void textSignaturesAreKeptOnlyForTheSameModel() {
        var same = assistant(StopReason.STOP, new TextContent("mine", "msg_1"));
        var other = assistantFrom("openai", "gpt", StopReason.STOP, new TextContent("theirs", "msg_2"));

        var out = apply(UserMessage.of("Hi"), same, UserMessage.of("Again"), other);

        assertThat(((AssistantMessage) out.get(1)).content()).containsExactly(new TextContent("mine", "msg_1"));
        assertThat(((AssistantMessage) out.get(3)).content()).containsExactly(new TextContent("theirs"));
    }

    @Test
    void toolCallSignaturesAreKeptOnlyForTheSameModel() {
        var mine = new ToolCall("call_a", "read", json("{}"), null, "sig_1");
        var theirs = new ToolCall("call_b", "read", json("{}"), null, "sig_2");

        var out = apply(UserMessage.of("Hi"),
                assistant(StopReason.TOOL_USE, mine),
                result("call_a", false, new TextContent("ok")),
                assistantFrom("openai", "gpt", StopReason.TOOL_USE, theirs),
                result("call_b", false, new TextContent("ok")));

        assertThat(((AssistantMessage) out.get(1)).toolCalls()).containsExactly(mine);
        assertThat(((AssistantMessage) out.get(3)).toolCalls())
                .containsExactly(new ToolCall("CALL_B", "read", json("{}"), null));
    }

    @Test
    void foreignToolCallIdsAreNormalizedAndResultsFollow() {
        var call = ToolCall.of("call_a", "read", json("{}"));
        var out = apply(UserMessage.of("Hi"),
                assistantFrom("openai", "gpt", StopReason.TOOL_USE, call),
                result("call_a", false, new TextContent("ok")));

        assertThat(((AssistantMessage) out.get(1)).toolCalls().getFirst().id()).isEqualTo("CALL_A");
        assertThat(((ToolResultMessage) out.get(2)).toolCallId()).isEqualTo("CALL_A");
    }

    @Test
    void sameModelToolCallIdsAreKept() {
        var out = apply(UserMessage.of("Hi"),
                assistant(StopReason.TOOL_USE, ToolCall.of("call_a", "read", json("{}"))),
                result("call_a", false, new TextContent("ok")));

        assertThat(((ToolResultMessage) out.get(2)).toolCallId()).isEqualTo("call_a");
    }

    @Test
    void failedAndAbortedTurnsAreSkipped() {
        var out = apply(UserMessage.of("Hi"),
                assistant(StopReason.ERROR, new TextContent("half")),
                assistant(StopReason.ABORTED, ToolCall.of("x", "read", json("{}"))),
                UserMessage.of("Again"));

        assertThat(out).hasSize(2).allMatch(UserMessage.class::isInstance);
    }

    @Test
    void unansweredToolCallsGetSyntheticErrorResults() {
        var out = apply(UserMessage.of("Hi"),
                assistant(StopReason.TOOL_USE,
                        ToolCall.of("a", "read", json("{}")), ToolCall.of("b", "write", json("{}"))),
                result("a", false, new TextContent("ok")),
                UserMessage.of("Never mind"));

        assertThat(out).hasSize(5);
        var synthetic = (ToolResultMessage) out.get(3);
        assertThat(synthetic.toolCallId()).isEqualTo("b");
        assertThat(synthetic.toolName()).isEqualTo("write");
        assertThat(synthetic.isError()).isTrue();
        assertThat(synthetic.content()).containsExactly(new TextContent(MessageTransform.NO_RESULT));
        assertThat(out.get(4)).isInstanceOf(UserMessage.class);
    }

    @Test
    void trailingToolCallsAreAnswered() {
        var out = apply(UserMessage.of("Hi"), assistant(StopReason.TOOL_USE, ToolCall.of("a", "read", json("{}"))));

        assertThat(out.getLast()).isInstanceOf(ToolResultMessage.class);
    }

    @Test
    void systemMessageBetweenCallAndResultsMovesAfterTheResults() {
        var system = SystemMessage.of("Note");
        var out = apply(UserMessage.of("Hi"),
                assistant(StopReason.TOOL_USE, ToolCall.of("a", "read", json("{}"))),
                system,
                result("a", false, new TextContent("ok")),
                UserMessage.of("Next"));

        assertThat(out).extracting(m -> m.getClass().getSimpleName()).containsExactly(
                "UserMessage", "AssistantMessage", "ToolResultMessage", "SystemMessage", "UserMessage");
    }

    @Test
    void imagesAreKeptForImageModels() {
        var user = new UserMessage(List.of(new ImageContent("image/png", "A")), java.time.Instant.EPOCH);

        assertThat(apply(user)).containsExactly(user);
    }

    @Test
    void splitErrorImagesOnlyForErrorResultsWithImages() {
        assertThat(MessageTransform.splitErrorImages(result("a", false, new ImageContent("image/png", "A")))).isEmpty();
        assertThat(MessageTransform.splitErrorImages(result("a", true, new TextContent("x")))).isEmpty();

        var split = MessageTransform.splitErrorImages(result("a", true,
                new ImageContent("image/png", "A"), new ImageContent("image/png", "B"), new TextContent("x")));

        assertThat(split).hasValueSatisfying(s -> {
            assertThat(s.content()).containsExactly(
                    new TextContent(MessageTransform.ERROR_TOOL_IMAGE_PLACEHOLDER), new TextContent("x"));
            assertThat(s.images()).hasSize(2);
            assertThat(s.caption()).isEqualTo("Images from the error result of tool call a (read):");
        });
    }
}
