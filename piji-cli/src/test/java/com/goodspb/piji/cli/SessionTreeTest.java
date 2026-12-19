package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.session.SessionManager;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class SessionTreeTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final SessionManager sessions = SessionManager.inMemory(Path.of("/work"));

    private String user(String text) {
        return sessions.appendMessage(AgentMessage.of(new UserMessage(List.of(new TextContent(text)), Instant.EPOCH)));
    }

    private String assistant(StopReason reason, @Nullable String error, AssistantContent... content) {
        return sessions.appendMessage(AgentMessage.of(new AssistantMessage(List.of(content), Api.FAUX, "faux", "m",
                Usage.EMPTY, reason, error, Instant.EPOCH)));
    }

    private List<String> render(int width) {
        return SessionTree.render(sessions.tree(), sessions.branchPath(), Theme.PLAIN, width);
    }

    @Test
    void bookkeepingAndToolCallOnlyRepliesAreLeftOutAndToolResultsShowTheirCall() {
        sessions.appendModelChange("faux", "m");
        sessions.appendMessage(AgentMessage.of(SystemMessage.of("system")));
        String question = user("list\nthe files");
        var call = new ToolCall("c1", "bash", JSON.createObjectNode().put("command", "ls -la"), null);
        assistant(StopReason.TOOL_USE, null, call);
        sessions.appendMessage(AgentMessage.of(new ToolResultMessage("c1", "bash", List.of(new TextContent("a")),
                null, false, Instant.EPOCH)));
        String answer = assistant(StopReason.STOP, null, new TextContent("One file."));
        sessions.appendLabelChange(question, "start");
        sessions.branch(answer);
        assistant(StopReason.ABORTED, null);
        sessions.branch(answer);
        assistant(StopReason.ERROR, "server\nexploded");

        List<String> lines = render(0);

        assertThat(lines).hasSize(5);
        assertThat(lines.get(0)).matches("• \\w{8} \\[start] user: list the files");
        assertThat(lines.get(1)).matches("• \\w{8} \\[bash] ls -la");
        assertThat(lines.get(2)).matches("• \\w{8} assistant: One file\\.");
        assertThat(lines.get(3)).matches("├─   \\w{8} assistant: \\(aborted\\)");
        assertThat(lines.get(4)).matches("└─ • \\w{8} assistant: server exploded ← current");
    }

    @Test
    void longTextIsCutToTheWidthAndAnEmptySessionHasNoLines() {
        assertThat(render(40)).isEmpty();
        user("x".repeat(100));

        String line = render(40).getFirst();

        assertThat(line).hasSize(39).contains("…").endsWith("… ← current");
    }
}
