package com.goodspb.piji.ai;

import static com.goodspb.piji.ai.TestMessages.args;
import static com.goodspb.piji.ai.TestMessages.sections;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MessagesTest {

    @Test
    void systemMessageKeepsSectionOrderAndNullValues() {
        var source = sections("b", "B", "a", null);

        var message = TestMessages.system("", source);
        source.put("c", "C");

        assertThat(message.sections().keySet()).containsExactly("b", "a");
        assertThat(message.sections()).containsEntry("b", "B").containsKey("a");
        assertThat(message.sections().get("a")).isNull();
        assertThatThrownBy(() -> message.sections().put("x", "X")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void assistantMessageTextJoinsTextBlocksOnly() {
        var message = assistant(List.of(
                new TextContent("one"),
                ThinkingContent.of("hmm", null),
                ToolCall.of("c1", "read", args("path", "a")),
                new TextContent("two")));

        assertThat(message.text()).isEqualTo("one\ntwo");
        assertThat(message.toolCalls()).extracting(ToolCall::id).containsExactly("c1");
    }

    @Test
    void messageListsAreDefensiveCopies() {
        var content = new ArrayList<UserContent>(List.of(new TextContent("a")));

        var message = new UserMessage(content, Instant.EPOCH);
        content.add(new TextContent("b"));

        assertThat(message.content()).hasSize(1);
    }

    @Test
    void contentSwitchIsExhaustiveOverAllBlockTypes() {
        List<Content> blocks = List.of(
                new TextContent("t"),
                ThinkingContent.of("th", "sig"),
                new ImageContent("image/png", "AAAA"),
                ToolCall.of("c1", "read", args("path", "a")));

        var kinds = blocks.stream().map(MessagesTest::kind).toList();

        assertThat(kinds).containsExactly("text", "thinking", "image", "toolCall");
    }

    private static String kind(Content content) {
        // No default branch: the compiler checks that every permitted block type is handled.
        return switch (content) {
            case TextContent text -> "text";
            case ThinkingContent thinking -> "thinking";
            case ImageContent image -> "image";
            case ToolCall call -> "toolCall";
        };
    }

    private static AssistantMessage assistant(List<AssistantContent> content) {
        return new AssistantMessage(
                content, Api.FAUX, "faux", "echo", Usage.EMPTY, StopReason.STOP, null, Instant.EPOCH);
    }
}
