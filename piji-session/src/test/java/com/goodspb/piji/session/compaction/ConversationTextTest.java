package com.goodspb.piji.session.compaction;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserMessage;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;

class ConversationTextTest {

    @Test
    void serializesEachRoleAsALabeledBlock() {
        var arguments = JsonNodeFactory.instance.objectNode().put("path", "a.txt").put("limit", 5);
        var reply = new AssistantMessage(List.of(new ThinkingContent("secret", "sig", false),
                new TextContent("Let me look."), new TextContent("Then fix it."),
                ToolCall.of("c1", "read", arguments), ToolCall.of("c2", "ls",
                        JsonNodeFactory.instance.objectNode())),
                Api.FAUX, "faux", "model", Usage.EMPTY, StopReason.TOOL_USE, null, Messages.TIME);
        var text = ConversationText.serialize(List.of(
                SystemMessage.of("system"),
                UserMessage.of("Fix the bug"),
                reply,
                new ToolResultMessage("c1", "read", List.of(new TextContent("contents")), null, false,
                        Messages.TIME)));
        assertThat(text).isEqualTo("""
                [User]: Fix the bug

                [Assistant]: Let me look.
                Then fix it.

                [Assistant tool calls]: read(path="a.txt", limit=5); ls()

                [Tool result]: contents""");
    }

    @Test
    void truncatesLongToolResults() {
        var result = new ToolResultMessage("c1", "read", List.of(new TextContent("x".repeat(2010))), null, false,
                Messages.TIME);
        assertThat(ConversationText.serialize(List.of(result)))
                .isEqualTo("[Tool result]: " + "x".repeat(2000) + "\n\n[... 10 more characters truncated]");
    }

    @Test
    void truncationKeepsSurrogatePairsWhole() {
        assertThat(ConversationText.truncate("ab😀c", 3)).startsWith("ab\n\n");
        assertThat(ConversationText.truncate("short", 10)).isEqualTo("short");
    }
}
