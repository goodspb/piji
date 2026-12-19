package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class EventPrinterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AssistantMessage PARTIAL = message(StopReason.STOP, null, List.of());

    private final List<String> lines = new ArrayList<>();
    private final EventPrinter printer = new EventPrinter(Theme.PLAIN, () -> 80, lines::add);

    private static AssistantMessage message(StopReason reason, @Nullable String error, List<AssistantContent> content) {
        return new AssistantMessage(content, Api.ANTHROPIC_MESSAGES, "p", "m", Usage.EMPTY, reason, error,
                Instant.EPOCH);
    }

    private void update(AssistantEvent event) {
        printer.accept(new AgentEvent.MessageUpdate(new LlmMessage(PARTIAL), event));
    }

    private void thinking(String text) {
        update(new AssistantEvent.ThinkingStart(0, PARTIAL));
        update(new AssistantEvent.ThinkingDelta(0, text, PARTIAL));
        update(new AssistantEvent.ThinkingEnd(0, new ThinkingContent(text, null, false), PARTIAL));
    }

    private void text(String... deltas) {
        for (String delta : deltas) {
            update(new AssistantEvent.TextDelta(1, delta, PARTIAL));
        }
    }

    private void end(StopReason reason, @Nullable String error) {
        printer.accept(new AgentEvent.MessageEnd(new LlmMessage(message(reason, error, List.of()))));
    }

    private void tool(String id, String output, int lineCount) {
        var args = JSON.createObjectNode().put("command", "run " + id);
        printer.accept(new AgentEvent.ToolExecutionStart(id, "bash", args));
        printer.accept(new AgentEvent.ToolExecutionEnd(id, "bash", ToolResult.text(output.repeat(lineCount)), false));
    }

    @Test
    void thinkingTextAndToolsAreBlocksSeparatedByBlankLines() {
        printer.accept(new AgentEvent.AgentStart());
        printer.accept(new AgentEvent.MessageStart(new LlmMessage(PARTIAL)));
        thinking("plan\nmore");
        text("\n# Do", "ne\n\nnow **go**", "\n\n");
        end(StopReason.TOOL_USE, null);
        tool("a", "ok\n", 1);
        tool("b", "ok\n", 1);

        assertThat(lines).containsExactly("plan", "more", "", "Done", "", "now go", "", "● bash  run a", "  ok", "",
                "● bash  run b", "  ok");
    }

    @Test
    void hiddenThinkingIsOneLineAndShowingItAgainReprintsTheLastOne() {
        printer.toggleThinking();
        thinking("secret\nplan");
        printer.toggleThinking();

        assertThat(lines).containsExactly("Thinking: hidden", "Thinking...", "Thinking: shown", "secret", "plan");
    }

    @Test
    void expandingReprintsTheLastCollapsedToolAndLaterToolsAreExpanded() {
        tool("a", "x\n", 7);
        lines.clear();

        printer.toggleTools();
        assertThat(lines).hasSize(9).startsWith("Tool output: expanded", "● bash  run a", "  x");
        lines.clear();
        tool("b", "y\n", 7);
        assertThat(lines).hasSize(9).startsWith("", "● bash  run b")
                .doesNotContain("  ... (2 earlier lines, ctrl+o to expand)");
        lines.clear();
        printer.toggleTools();
        assertThat(lines).containsExactly("Tool output: collapsed");
    }

    @Test
    void aToolBlockIsPrintedWholeWhenOtherOutputCameAfterItsTitle() {
        var args = JSON.createObjectNode().put("command", "one");
        printer.accept(new AgentEvent.ToolExecutionStart("a", "bash", args));
        printer.accept(new AgentEvent.ToolExecutionStart("b", "bash", args.deepCopy().put("command", "two")));
        printer.accept(new AgentEvent.ToolExecutionEnd("a", "bash", ToolResult.text("1"), false));

        assertThat(lines).containsExactly("● bash  one", "", "● bash  two", "", "● bash  one", "  1");
    }

    @Test
    void userMessagesAfterThePromptAreShownAsDeliveredQueuedMessages() {
        printer.accept(new AgentEvent.AgentStart());
        printer.accept(new AgentEvent.MessageStart(new LlmMessage(UserMessage.of("the prompt"))));
        text("working\n");
        printer.accept(new AgentEvent.MessageStart(new LlmMessage(UserMessage.of("steer\nmore"))));
        printer.accept(new AgentEvent.AgentStart());
        printer.accept(new AgentEvent.MessageStart(new LlmMessage(UserMessage.of("next prompt"))));

        assertThat(lines).containsExactly("working", "", "> steer", "  more");
    }

    @Test
    void errorsAbortsAndTruncationAreNoticesAfterTheText() {
        text("partial");
        end(StopReason.ABORTED, "Request was aborted");
        end(StopReason.ERROR, "boom");
        end(StopReason.LENGTH, null);

        assertThat(lines).containsExactly("partial", "", "Operation aborted", "", "Error: boom", "",
                "Response was truncated before completion.");
    }

    @Test
    void replayPrintsASessionsMessagesAsTheyLookedWhenTheyRan() {
        var args = JSON.createObjectNode().put("command", "ls");
        var call = new ToolCall("c1", "bash", args, null);
        List<AgentMessage> messages = List.of(
                AgentMessage.of(SystemMessage.of("system")),
                AgentMessage.of(new UserMessage(List.of(new TextContent("list\nfiles")), Instant.EPOCH)),
                AgentMessage.of(message(StopReason.TOOL_USE, null,
                        List.of(new ThinkingContent("look", null, false), call))),
                AgentMessage.of(new ToolResultMessage("c1", "bash", List.of(new TextContent("a.txt")), null, false,
                        Instant.EPOCH)),
                AgentMessage.of(message(StopReason.STOP, null, List.of(new TextContent("One **file**.")))),
                AgentMessage.of(new UserMessage(List.of(new TextContent("again")), Instant.EPOCH)),
                AgentMessage.of(message(StopReason.ERROR, "boom", List.of())));

        printer.replay(messages);

        assertThat(lines).containsExactly("> list", "  files", "look", "", "● bash  ls", "  a.txt", "",
                "One file.", "", "> again", "Error: boom", "");
    }
}
