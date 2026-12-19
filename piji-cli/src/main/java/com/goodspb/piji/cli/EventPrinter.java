package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.ToolCall;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Turns agent events into appended lines, after Pi's assistant message and tool execution components: thinking
 * in a muted italic (or one {@code Thinking...} line when hidden), assistant text as Markdown, and tool calls
 * as {@link ToolBlock}s. Blocks of different kinds, and tool calls, are separated by a blank line.
 *
 * <p>Text is printed a whole line at a time, so the same output can go above an active prompt. Nothing printed
 * is redrawn: {@link #toggleTools()} and {@link #toggleThinking()} change how later output looks and reprint
 * the most recent block that was collapsed or hidden. Events come from the agent thread and toggles from the
 * reader thread, so every entry point is synchronized.
 */
final class EventPrinter {

    private static final String HIDDEN_THINKING = "Thinking...";

    /** What was printed last, to decide where blank lines go. */
    private enum Block { NONE, THINKING, TEXT, TOOL, NOTICE }

    private final Theme theme;
    private final Consumer<String> lines;
    private final MarkdownLines markdown;
    private final ToolBlock tools;
    private final Map<String, JsonNode> toolArgs = new HashMap<>();
    private final StringBuilder pending = new StringBuilder();

    private boolean expandTools;
    private boolean hideThinking;
    private Block last = Block.NONE;
    /** Blank lines inside the current text block, printed only when more text follows. */
    private int blankLines;
    /** The tool call whose title is the last line printed, if any. */
    private @Nullable String titledToolCall;
    private ToolBlock.@Nullable Call lastCollapsedTool;
    private @Nullable String lastHiddenThinking;

    /**
     * Creates a printer.
     *
     * @param theme the styles
     * @param width the terminal width in columns, or 0 if unknown
     * @param lines receives each finished line
     */
    EventPrinter(Theme theme, IntSupplier width, Consumer<String> lines) {
        this.theme = theme;
        this.lines = lines;
        this.markdown = new MarkdownLines(theme, width);
        this.tools = new ToolBlock(theme);
    }

    synchronized void accept(AgentEvent event) {
        switch (event) {
            case AgentEvent.AgentStart start -> last = Block.NONE;
            case AgentEvent.MessageStart start -> {
                markdown.reset();
                blankLines = 0;
            }
            case AgentEvent.MessageUpdate(var message, AssistantEvent update) -> assistantUpdate(update);
            case AgentEvent.MessageEnd(LlmMessage(AssistantMessage message)) -> assistantEnd(message);
            case AgentEvent.ToolExecutionStart start -> toolStart(start);
            case AgentEvent.ToolExecutionEnd end -> toolEnd(end);
            case AgentEvent.AgentEnd end -> lines.accept("");
            default -> { }
        }
    }

    /** Ctrl+O: switches tool output between collapsed and expanded, reprinting the last collapsed call. */
    synchronized void toggleTools() {
        expandTools = !expandTools;
        titledToolCall = null;
        lines.accept(theme.muted("Tool output: " + (expandTools ? "expanded" : "collapsed")));
        if (expandTools && lastCollapsedTool != null) {
            tools.render(lastCollapsedTool, true).lines().forEach(lines);
            lastCollapsedTool = null;
        }
    }

    /** Ctrl+T: shows or hides thinking, reprinting the last hidden thinking when it is shown again. */
    synchronized void toggleThinking() {
        hideThinking = !hideThinking;
        titledToolCall = null;
        lines.accept(theme.muted("Thinking: " + (hideThinking ? "hidden" : "shown")));
        if (!hideThinking && lastHiddenThinking != null) {
            lastHiddenThinking.strip().lines().map(theme::thinking).forEach(lines);
            lastHiddenThinking = null;
        }
    }

    private void assistantUpdate(AssistantEvent update) {
        switch (update) {
            case AssistantEvent.ThinkingStart start -> {
                flushText();
                begin(Block.THINKING);
                if (hideThinking) {
                    lines.accept(theme.thinking(HIDDEN_THINKING));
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
            lines.accept(theme.error(notice));
        }
    }

    private void toolStart(AgentEvent.ToolExecutionStart start) {
        flushText();
        toolArgs.put(start.toolCallId(), start.args());
        begin(Block.TOOL);
        lines.accept(tools.title(start.toolName(), start.args()));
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
        block.forEach(lines);
        titledToolCall = null;
        if (rendered.collapsed()) {
            lastCollapsedTool = call;
        }
    }

    private void thinkingLine(String line) {
        lines.accept(theme.thinking(line));
    }

    private void textLine(String line) {
        if (line.isBlank()) {
            // Leading blank lines are dropped and inner ones wait for more text, as Pi trims the text.
            blankLines += last == Block.TEXT ? 1 : 0;
            return;
        }
        begin(Block.TEXT);
        for (; blankLines > 0; blankLines--) {
            lines.accept("");
        }
        lines.accept(markdown.render(line));
    }

    private void flushText() {
        flushPending(this::textLine);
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
            lines.accept("");
        }
        titledToolCall = null;
        last = block;
    }
}
