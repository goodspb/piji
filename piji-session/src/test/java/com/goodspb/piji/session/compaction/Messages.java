package com.goodspb.piji.session.compaction;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UsageCost;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.node.JsonNodeFactory;

/** Message builders for the compaction tests. */
final class Messages {

    static final Instant TIME = Instant.parse("2026-01-01T00:00:00Z");

    private Messages() {}

    /** A user message of {@code tokens} estimated tokens. */
    static AgentMessage user(int tokens) {
        return AgentMessage.of(UserMessage.of("u".repeat(tokens * 4)));
    }

    static AgentMessage user(String text) {
        return AgentMessage.of(UserMessage.of(text));
    }

    /** An assistant reply of {@code tokens} estimated tokens, without usage. */
    static AgentMessage assistant(int tokens) {
        return assistant(List.of(new TextContent("a".repeat(tokens * 4))), Usage.EMPTY, StopReason.STOP);
    }

    static AgentMessage assistant(String text, long totalTokens) {
        var usage = new Usage(totalTokens, 0, 0, 0, totalTokens, UsageCost.ZERO);
        return assistant(List.of(new TextContent(text)), usage, StopReason.STOP);
    }

    static AgentMessage assistant(List<AssistantContent> content, Usage usage, StopReason stop) {
        return AgentMessage.of(new AssistantMessage(content, Api.FAUX, "faux", "model", usage, stop, null, TIME));
    }

    static ToolCall call(String id, String name, String path) {
        return ToolCall.of(id, name, JsonNodeFactory.instance.objectNode().put("path", path));
    }

    static AgentMessage toolCalls(ToolCall... calls) {
        return assistant(List.of(calls), Usage.EMPTY, StopReason.TOOL_USE);
    }

    /** A tool result of {@code tokens} estimated tokens. */
    static AgentMessage result(String callId, int tokens) {
        return result(callId, "r".repeat(tokens * 4));
    }

    static AgentMessage result(String callId, String text) {
        return AgentMessage.of(
                new ToolResultMessage(callId, "read", List.of(new TextContent(text)), null, false, TIME));
    }
}
