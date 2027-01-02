package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.coding.CodingMessage;
import com.goodspb.piji.coding.resources.SkillInvocation;
import com.goodspb.piji.session.CompactionEvent;
import com.goodspb.piji.session.SessionMessage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Turns agent events into appended lines, after Pi's assistant message and tool execution components: thinking
 * in a muted italic (or one {@code Thinking...} line when hidden), assistant text as Markdown, and tool calls
 * as {@link ToolBlock}s, compactions as Pi's compaction summary component, and shell commands typed with
 * {@code !} as {@link BashBlock}s. Blocks of different kinds, and tool calls, are separated by a blank line.
 *
 * <p>Text is printed a whole line at a time, and a table once it is complete, so the same output can go above an
 * active prompt. Nothing printed is redrawn: {@link #toggleTools()} and {@link #toggleThinking()} change how later output looks and reprint
 * the most recent block that was collapsed or hidden. Events come from the agent thread and toggles from the
 * reader thread, so state changes under a lock and lines are printed after it is released.
 */
final class EventPrinter {

    private static final String HIDDEN_THINKING = "Thinking...";

    /** What was printed last, to decide where blank lines go. */
    private enum Block { NONE, THINKING, TEXT, TOOL, NOTICE }

    private final Theme theme;
    private final Consumer<String> sink;
    private final MarkdownLines markdown;
    private final ToolBlock tools;
    private final BashBlock bash;
    private final Map<String, JsonNode> toolArgs = new HashMap<>();
    private final StringBuilder pending = new StringBuilder();

    private boolean expandTools;
    private boolean hideThinking;
    private Block last = Block.NONE;
    /** Blank lines inside the current text block, printed only when more text follows. */
    private int blankLines;
    /** The tool call whose title is the last line printed, if any. */
    private @Nullable String titledToolCall;
    /** Prints the newest collapsed tool call or compaction summary expanded, for Ctrl+O. */
    private @Nullable Runnable lastCollapsed;
    private @Nullable String lastHiddenThinking;
    /** User messages seen in the current run; the first is the prompt, which is on screen already. */
    private int userMessages;
    /** The lines of the call in progress, printed once the lock is released. */
    private @Nullable List<String> batch;
    /** How many lines were printed, to tell whether a running shell command's lines are still the last ones. */
    private long printed;
    /** The value of {@link #printed} after the running shell command's lines, or -1. */
    private long bashMark = -1;

    /**
     * Creates a printer.
     *
     * @param theme the styles
     * @param width the terminal width in columns, or 0 if unknown
     * @param lines receives each finished line
     */
    EventPrinter(Theme theme, IntSupplier width, Consumer<String> lines) {
        this.theme = theme;
        this.sink = lines;
        this.markdown = new MarkdownLines(theme, width);
        this.tools = new ToolBlock(theme);
        this.bash = new BashBlock(theme);
    }

    void accept(AgentEvent event) {
        emit(() -> handle(event));
    }

    /**
     * Shows a compaction, as Pi's {@code compaction_start} and {@code compaction_end} handling: a status line while
     * it runs, then the summary block, or why it did not finish.
     *
     * @param event the event
     */
    void accept(CompactionEvent event) {
        emit(() -> compaction(event));
    }

    /**
     * Prints the messages of a session that was opened or switched to, as Pi's {@code renderInitialMessages}:
     * user messages as if typed, then thinking, text, notices and tool calls as they looked when they ran.
     *
     * @param messages the session's messages, as the agent holds them
     */
    void replay(List<AgentMessage> messages) {
        emit(() -> {
            last = Block.NONE;
            titledToolCall = null;
            toolArgs.clear();
            messages.forEach(this::replayMessage);
            if (last != Block.NONE) {
                out("");
            }
        });
    }

    /**
     * Shows that a shell command typed with {@code !} started: the command, then a line saying it runs.
     *
     * @param command the command
     * @param excludeFromContext whether it was typed with {@code !!}
     */
    void bashStart(String command, boolean excludeFromContext) {
        emit(() -> {
            flushText();
            begin(Block.TOOL);
            out(bash.header(command, excludeFromContext));
            out(ToolBlock.INDENT + theme.muted(BashBlock.RUNNING));
            bashMark = printed;
        });
    }

    /**
     * Shows how a shell command ended: its output and status under the lines {@link #bashStart} printed, or the
     * whole block again when other output came in between.
     *
     * @param execution the command and how it ended
     */
    void bashEnd(CodingMessage.BashExecution execution) {
        emit(() -> {
            ToolBlock.Rendered rendered = bash.render(execution, expandTools);
            List<String> lines = rendered.lines();
            if (printed == bashMark) {
                lines = lines.subList(1, lines.size());
            } else {
                begin(Block.TOOL);
            }
            lines.forEach(this::out);
            bashMark = -1;
            if (rendered.collapsed()) {
                lastCollapsed = () -> bash.render(execution, true).lines().forEach(this::out);
            }
        });
    }

    /** Ctrl+O: switches tool output between collapsed and expanded, reprinting the last collapsed call. */
    void toggleTools() {
        emit(this::switchTools);
    }

    /** Ctrl+T: shows or hides thinking, reprinting the last hidden thinking when it is shown again. */
    void toggleThinking() {
        emit(this::switchThinking);
    }

    /**
     * Runs an update under the lock and prints its lines after releasing it, so a sink that takes the line
     * reader's lock never waits while this lock is held: the reader calls in here from its key bindings.
     */
    private void emit(Runnable update) {
        List<String> printed;
        synchronized (this) {
            batch = new ArrayList<>();
            try {
                update.run();
            } finally {
                printed = batch;
                batch = null;
            }
        }
        printed.forEach(sink);
    }

    private void out(String line) {
        if (batch != null) {
            batch.add(line);
            printed++;
        }
    }

    private void handle(AgentEvent event) {
        switch (event) {
            case AgentEvent.AgentStart start -> {
                last = Block.NONE;
                userMessages = 0;
            }
            case AgentEvent.MessageStart(LlmMessage(UserMessage message)) -> userMessage(message);
            case AgentEvent.MessageStart start -> {
                markdown.reset();
                blankLines = 0;
            }
            case AgentEvent.MessageUpdate(var message, AssistantEvent update) -> assistantUpdate(update);
            case AgentEvent.MessageEnd(LlmMessage(AssistantMessage message)) -> assistantEnd(message);
            case AgentEvent.ToolExecutionStart start -> toolStart(start);
            case AgentEvent.ToolExecutionEnd end -> toolEnd(end);
            case AgentEvent.AgentEnd end -> out("");
            default -> { }
        }
    }

    private void switchTools() {
        expandTools = !expandTools;
        titledToolCall = null;
        out(theme.muted("Tool output: " + (expandTools ? "expanded" : "collapsed")));
        if (expandTools && lastCollapsed != null) {
            lastCollapsed.run();
            lastCollapsed = null;
        }
    }

    private void switchThinking() {
        hideThinking = !hideThinking;
        titledToolCall = null;
        out(theme.muted("Thinking: " + (hideThinking ? "hidden" : "shown")));
        if (!hideThinking && lastHiddenThinking != null) {
            lastHiddenThinking.strip().lines().map(theme::thinking).forEach(this::out);
            lastHiddenThinking = null;
        }
    }

    /**
     * A user message of the run. The first is the prompt, on screen already as typed, so only the skill block of
     * a {@code /skill:name} command is shown for it; a queued message, steering or a follow-up, is shown whole.
     */
    private void userMessage(UserMessage message) {
        boolean prompt = userMessages++ == 0;
        Optional<SkillInvocation> skill = SkillInvocation.parse(text(message));
        if (prompt && skill.isEmpty()) {
            return;
        }
        flushText();
        if (skill.isPresent()) {
            skillBlock(skill.get());
            if (!prompt && skill.get().userMessage() != null) {
                begin(Block.NOTICE);
                userLines(skill.get().userMessage());
            }
            return;
        }
        begin(Block.NOTICE);
        userLines(text(message));
    }

    /** A user message as if typed; a skill command's message as Pi's: the skill block, then the request. */
    private void userMessageLines(UserMessage message) {
        Optional<SkillInvocation> skill = SkillInvocation.parse(text(message));
        if (skill.isEmpty()) {
            userLines(text(message));
            return;
        }
        skillBlock(skill.get());
        if (skill.get().userMessage() != null) {
            out("");
            userLines(skill.get().userMessage());
        }
    }

    private static String text(UserMessage message) {
        return message.content().stream().filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text()).collect(Collectors.joining("\n"));
    }

    private void userLines(String text) {
        text.lines().findFirst().ifPresent(first -> out(theme.bold("> ") + first));
        text.lines().skip(1).forEach(line -> out("  " + line));
    }

    /** Pi's skill invocation component: one line, or the label, the name and the instructions when expanded. */
    private void skillBlock(SkillInvocation skill) {
        begin(Block.NOTICE);
        if (expandTools) {
            skillLines(skill);
        } else {
            out(theme.accent(theme.bold("[skill] ")) + skill.name() + theme.muted(" (Ctrl+O to expand)"));
            lastCollapsed = () -> skillLines(skill);
        }
    }

    private void skillLines(SkillInvocation skill) {
        out(theme.accent(theme.bold("[skill]")));
        markdown.document("**" + skill.name() + "**\n\n" + skill.content()).forEach(this::out);
    }

    private void replayMessage(AgentMessage message) {
        switch (message) {
            case LlmMessage(UserMessage user) -> {
                // As a typed prompt: a blank line after the previous turn, none before the reply.
                if (last != Block.NONE) {
                    out("");
                }
                last = Block.NONE;
                userMessageLines(user);
                last = Block.NONE;
            }
            case LlmMessage(AssistantMessage assistant) -> replayAssistant(assistant);
            case LlmMessage(ToolResultMessage result) -> {
                JsonNode args = toolArgs.remove(result.toolCallId());
                var call = new ToolBlock.Call(result.toolName(),
                        args == null ? JsonNodeFactory.instance.objectNode() : args,
                        new ToolResult(result.content(), result.details(), result.isError()), result.isError());
                ToolBlock.Rendered rendered = tools.render(call, expandTools);
                begin(Block.TOOL);
                rendered.lines().forEach(this::out);
                if (rendered.collapsed()) {
                    lastCollapsed = () -> tools.render(call, true).lines().forEach(this::out);
                }
            }
            case SessionMessage.CompactionSummary summary -> summary(summary.summary(), summary.tokensBefore());
            case CodingMessage.BashExecution execution -> {
                ToolBlock.Rendered rendered = bash.render(execution, expandTools);
                begin(Block.TOOL);
                rendered.lines().forEach(this::out);
                if (rendered.collapsed()) {
                    lastCollapsed = () -> bash.render(execution, true).lines().forEach(this::out);
                }
            }
            default -> { }
        }
    }

    /** What to show while a compaction runs. */
    static String compacting(CompactionEvent.Reason reason) {
        return switch (reason) {
            case MANUAL -> "Compacting context... (Esc to cancel)";
            case THRESHOLD -> "Auto-compacting... (Esc to cancel)";
            case OVERFLOW -> "Context overflow detected, Auto-compacting... (Esc to cancel)";
        };
    }

    private void compaction(CompactionEvent event) {
        flushText();
        switch (event) {
            case CompactionEvent.Start start -> {
                begin(Block.NOTICE);
                out(theme.muted(compacting(start.reason())));
            }
            case CompactionEvent.End end when end.aborted() -> {
                begin(Block.NOTICE);
                out(end.reason() == CompactionEvent.Reason.MANUAL ? theme.error("Compaction cancelled")
                        : theme.muted("Auto-compaction cancelled"));
            }
            case CompactionEvent.End end when end.result() != null ->
                    summary(end.result().summary(), end.result().tokensBefore());
            case CompactionEvent.End end -> {
                if (end.errorMessage() != null) {
                    begin(Block.NOTICE);
                    out(theme.error(end.errorMessage()));
                }
            }
        }
    }

    /** Pi's compaction summary component: a label, then one line, or the whole summary when expanded. */
    private void summary(String summary, long tokensBefore) {
        begin(Block.NOTICE);
        out(theme.accent(theme.bold("[compaction]")));
        out("");
        String size = String.format(Locale.ROOT, "%,d", tokensBefore);
        if (expandTools) {
            summaryLines(summary, size);
        } else {
            out(theme.muted("Compacted from " + size + " tokens (Ctrl+O to expand)"));
            lastCollapsed = () -> summaryLines(summary, size);
        }
    }

    private void summaryLines(String summary, String size) {
        markdown.document("**Compacted from " + size + " tokens**\n\n" + summary).forEach(this::out);
    }

    private void replayAssistant(AssistantMessage message) {
        markdown.reset();
        blankLines = 0;
        for (AssistantContent content : message.content()) {
            switch (content) {
                case ThinkingContent thinking when !thinking.thinking().isBlank() -> {
                    begin(Block.THINKING);
                    if (hideThinking) {
                        out(theme.thinking(HIDDEN_THINKING));
                        lastHiddenThinking = thinking.thinking();
                    } else {
                        thinking.thinking().strip().lines().forEach(this::thinkingLine);
                    }
                }
                case TextContent text -> {
                    text.text().lines().forEach(this::textLine);
                    flushText();
                }
                case ToolCall call -> toolArgs.put(call.id(), call.arguments());
                default -> { }
            }
        }
        assistantEnd(message);
    }

    private void assistantUpdate(AssistantEvent update) {
        switch (update) {
            case AssistantEvent.ThinkingStart start -> {
                flushText();
                begin(Block.THINKING);
                if (hideThinking) {
                    out(theme.thinking(HIDDEN_THINKING));
                }
            }
            case AssistantEvent.ThinkingDelta delta -> {
                if (!hideThinking) {
                    stream(delta.delta(), this::thinkingLine);
                }
            }
            case AssistantEvent.ThinkingEnd end -> {
                if (hideThinking) {
                    lastHiddenThinking = end.thinking().thinking();
                } else {
                    flushPending(this::thinkingLine);
                }
            }
            case AssistantEvent.TextDelta delta -> stream(delta.delta(), this::textLine);
            case AssistantEvent.TextEnd end -> flushText();
            default -> { }
        }
    }

    private void assistantEnd(AssistantMessage message) {
        flushText();
        String notice = switch (message.stopReason()) {
            case ERROR -> "Error: " + (message.errorMessage() == null ? "Unknown error" : message.errorMessage());
            case ABORTED -> message.errorMessage() != null && !message.errorMessage().equals("Request was aborted")
                    ? message.errorMessage() : "Operation aborted";
            case LENGTH -> "Response was truncated before completion.";
            default -> null;
        };
        // As in Pi, an aborted or failed message with tool calls leaves the error to its tool blocks.
        boolean hasToolCalls = message.content().stream().anyMatch(ToolCall.class::isInstance);
        if (notice != null && (message.stopReason() == StopReason.LENGTH || !hasToolCalls)) {
            begin(Block.NOTICE);
            out(theme.error(notice));
        }
    }

    private void toolStart(AgentEvent.ToolExecutionStart start) {
        flushText();
        toolArgs.put(start.toolCallId(), start.args());
        begin(Block.TOOL);
        out(tools.title(start.toolName(), start.args()));
        titledToolCall = start.toolCallId();
    }

    private void toolEnd(AgentEvent.ToolExecutionEnd end) {
        JsonNode args = toolArgs.remove(end.toolCallId());
        JsonNode known = args == null ? JsonNodeFactory.instance.objectNode() : args;
        var call = new ToolBlock.Call(end.toolName(), known, end.result(), end.isError());
        ToolBlock.Rendered rendered = tools.render(call, expandTools);
        List<String> block = rendered.lines();
        // The title is on screen when nothing was printed since it; otherwise, as with calls run in parallel,
        // print the block whole.
        if (end.toolCallId().equals(titledToolCall)) {
            block = block.subList(1, block.size());
        } else {
            begin(Block.TOOL);
        }
        block.forEach(this::out);
        titledToolCall = null;
        if (rendered.collapsed()) {
            lastCollapsed = () -> tools.render(call, true).lines().forEach(this::out);
        }
    }

    private void thinkingLine(String line) {
        out(theme.thinking(line));
    }

    private void textLine(String line) {
        if (line.isBlank()) {
            markdown.flush().forEach(this::out);
            // Leading blank lines are dropped and inner ones wait for more text, as Pi trims the text.
            blankLines += last == Block.TEXT ? 1 : 0;
            return;
        }
        begin(Block.TEXT);
        for (; blankLines > 0; blankLines--) {
            out("");
        }
        markdown.render(line).forEach(this::out);
    }

    private void flushText() {
        flushPending(this::textLine);
        markdown.flush().forEach(this::out);
        blankLines = 0;
    }

    private void stream(String delta, Consumer<String> line) {
        pending.append(delta);
        for (int newline = pending.indexOf("\n"); newline >= 0; newline = pending.indexOf("\n")) {
            line.accept(pending.substring(0, newline));
            pending.delete(0, newline + 1);
        }
    }

    private void flushPending(Consumer<String> line) {
        if (!pending.isEmpty()) {
            line.accept(pending.toString());
            pending.setLength(0);
        }
    }

    /** Starts a block: a blank line after a block of another kind, and before every tool call and notice. */
    private void begin(Block block) {
        if (last != Block.NONE && (last != block || block == Block.TOOL || block == Block.NOTICE)) {
            out("");
        }
        titledToolCall = null;
        last = block;
    }
}
