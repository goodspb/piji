package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UsageCost;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.session.SessionManager;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class SessionStatsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void countsEveryBranchAndSplitsCachedInput() {
        var sessions = SessionManager.inMemory(Path.of("/work"));
        sessions.appendMessage(AgentMessage.of(SystemMessage.of("system")));
        sessions.appendMessage(AgentMessage.of(new UserMessage(List.of(new TextContent("go")), Instant.EPOCH)));
        var call = new ToolCall("c1", "bash", JSON.createObjectNode().put("command", "ls"), null);
        var usage = new Usage(1_000, 50, 3_000, 1_000, 5_050, new UsageCost(0, 0, 0, 0, 0.0125));
        sessions.appendMessage(AgentMessage.of(new AssistantMessage(List.of(call), Api.FAUX, "faux", "m", usage,
                StopReason.TOOL_USE, null, Instant.EPOCH)));
        sessions.appendMessage(AgentMessage.of(new ToolResultMessage("c1", "bash", List.of(), null, false,
                Instant.EPOCH)));

        List<String> lines = SessionStats.of(sessions.entries()).lines(null, "abc", Theme.PLAIN);

        assertThat(lines).containsExactly("Session Info", "", "File: In-memory", "ID: abc", "", "Messages",
                "Total: 3", "User: 1", "Assistant: 1", "Tools: 1 calls, 1 results", "", "Tokens", "Input: 5,000",
                "  Cached: 3,000 (60.0%)", "  Uncached: 2,000 (1,000 written to cache)", "Output: 50",
                "Total: 5,050", "", "Cost", "Total: $0.013");
    }
}
