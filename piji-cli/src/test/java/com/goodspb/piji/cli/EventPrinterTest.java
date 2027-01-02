package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.session.CompactionEvent;
import com.goodspb.piji.session.CompactionEvent.Reason;
import com.goodspb.piji.session.SessionMessage;
import com.goodspb.piji.session.compaction.CompactionResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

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
    void aStreamedTableIsDrawnOnceItEndsAlsoAtTheEndOfTheMessage() {
        printer.accept(new AgentEvent.AgentStart());
        printer.accept(new AgentEvent.MessageStart(new LlmMessage(PARTIAL)));
        text("See:\n\n| a ", "| b |\n|---|", "---|\n| 1 | 2 |\n");
        assertThat(lines).containsExactly("See:", "");
        text("\nThen:\n| c |\n|---|\n| 3 |");
        end(StopReason.STOP, null);

        assertThat(lines).containsExactly("See:", "",
                "┌───┬───┐", "│ a │ b │", "├───┼───┤", "│ 1 │ 2 │", "└───┴───┘", "",
                "Then:", "┌───┐", "│ c │", "├───┤", "│ 3 │", "└───┘");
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

    private static final String SKILL_MESSAGE = "<skill name=\"haiku\" location=\"/s/haiku/SKILL.md\">\n"
            + "References are relative to /s/haiku.\n\nThree *lines*.\n</skill>";

    @Test
    void aSkillCommandShowsTheCollapsedSkillBlockThatCtrlOExpands() {
        printer.accept(new AgentEvent.AgentStart());
        printer.accept(new AgentEvent.MessageStart(new LlmMessage(UserMessage.of(SKILL_MESSAGE + "\n\nabout Java"))));
        text("done\n");
        printer.accept(new AgentEvent.MessageStart(new LlmMessage(UserMessage.of(SKILL_MESSAGE + "\n\nagain"))));
        printer.toggleTools();

        assertThat(lines).containsExactly("[skill] haiku (Ctrl+O to expand)", "", "done", "",
                "[skill] haiku (Ctrl+O to expand)", "", "> again", "Tool output: expanded", "[skill]", "haiku",
                "", "References are relative to /s/haiku.", "", "Three lines.");
    }

    @Test
    void replayShowsASkillBlockThenTheRequest() {
        printer.replay(List.of(
                AgentMessage.of(new UserMessage(List.of(new TextContent(SKILL_MESSAGE + "\n\nabout Java")),
                        Instant.EPOCH)),
                AgentMessage.of(message(StopReason.STOP, null, List.of(new TextContent("A haiku.")))),
                AgentMessage.of(new UserMessage(List.of(new TextContent(SKILL_MESSAGE)), Instant.EPOCH))));

        assertThat(lines).containsExactly("[skill] haiku (Ctrl+O to expand)", "", "> about Java", "A haiku.", "",
                "[skill] haiku (Ctrl+O to expand)");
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

    private static CompactionResult result(String summary) {
        return new CompactionResult(summary, "kept", 12_345, Usage.EMPTY, JsonNodeFactory.instance.objectNode());
    }

    @Test
    void compactionShowsItsStatusThenTheCollapsedSummaryThatCtrlOExpands() {
        printer.accept(new CompactionEvent.Start(Reason.THRESHOLD));
        printer.accept(new CompactionEvent.End(Reason.THRESHOLD, result("## Goal\nShip it"), false, false, null));
        printer.toggleTools();

        assertThat(lines).containsExactly("Auto-compacting... (Esc to cancel)", "", "[compaction]", "",
                "Compacted from 12,345 tokens (Ctrl+O to expand)", "Tool output: expanded",
                "Compacted from 12,345 tokens", "", "Goal", "Ship it");
    }

    @Test
    void compactionFailuresAndCancellationsAreReported() {
        printer.accept(new CompactionEvent.Start(Reason.MANUAL));
        printer.accept(new CompactionEvent.End(Reason.MANUAL, null, true, false, null));
        printer.accept(new CompactionEvent.Start(Reason.OVERFLOW));
        printer.accept(new CompactionEvent.End(Reason.OVERFLOW, null, false, false, "Context overflow recovery failed: x"));
        printer.accept(new CompactionEvent.End(Reason.THRESHOLD, null, true, false, null));

        assertThat(lines).containsExactly("Compacting context... (Esc to cancel)", "", "Compaction cancelled", "",
                "Context overflow detected, Auto-compacting... (Esc to cancel)", "",
                "Context overflow recovery failed: x", "", "Auto-compaction cancelled");
    }

    @Test
    void replayShowsACompactionSummary() {
        printer.replay(List.of(new SessionMessage.CompactionSummary("done", 999, Instant.EPOCH),
                AgentMessage.of(UserMessage.of("next"))));

        assertThat(lines).containsExactly("[compaction]", "", "Compacted from 999 tokens (Ctrl+O to expand)", "",
                "> next");
    }
    private static CodingMessage.BashExecution bash(String command, String output, @Nullable Integer exitCode,
            boolean cancelled, boolean excluded) {
        return new CodingMessage.BashExecution(command, output, exitCode, cancelled, false, null, null, excluded,
                Instant.EPOCH);
    }

    @Test
    void aShellCommandShowsItsOutputUnderTheRunningLine() {
        printer.bashStart("ls", false);
        printer.bashEnd(bash("ls", "a\nb\n", 0, false, false));

        assertThat(lines).containsExactly("$ ls", "  Running... (Esc to cancel)", "  a", "  b");
    }

    @Test
    void aShellCommandIsShownWholeWhenOtherOutputCameInBetween() {
        printer.bashStart("false", true);
        tool("t1", "x\n", 1);
        printer.bashEnd(bash("false", "", 1, false, true));

        assertThat(lines).containsExactly("$ false", "  Running... (Esc to cancel)", "", "● bash  run t1", "  x",
                "", "$ false", "  (exit 1)");
    }

    @Test
    void longShellOutputShowsItsLastLinesUntilCtrlOExpandsIt() {
        String output = "line\n".repeat(BashBlock.PREVIEW + 3);
        printer.bashStart("yes", false);
        printer.bashEnd(bash("yes", output, null, true, false));
        printer.toggleTools();

        assertThat(lines).hasSize(2 + 1 + BashBlock.PREVIEW + 1 + 1 + 1 + (BashBlock.PREVIEW + 3) + 1);
        assertThat(lines.get(2)).isEqualTo("  ... (3 earlier lines, ctrl+o to expand)");
        assertThat(lines.get(2 + 1 + BashBlock.PREVIEW)).isEqualTo("  (cancelled)");
        assertThat(lines.get(2 + 1 + BashBlock.PREVIEW + 1)).isEqualTo("Tool output: expanded");
        assertThat(lines.get(2 + 1 + BashBlock.PREVIEW + 2)).isEqualTo("$ yes");
        assertThat(lines.getLast()).isEqualTo("  (cancelled)");
    }

    @Test
    void replayShowsShellCommandsAndTheirTruncation() {
        var truncated = new CodingMessage.BashExecution("cat big", "tail", 0, false, true, "/tmp/out.log", null,
                false, Instant.EPOCH);
        printer.replay(List.of(AgentMessage.of(UserMessage.of("hi")), truncated,
                bash("pwd", "/work", 0, false, true)));

        assertThat(lines).containsExactly("> hi", "$ cat big", "  tail",
                "  [Output truncated. Full output: /tmp/out.log]", "", "$ pwd", "  /work", "");
    }
}
