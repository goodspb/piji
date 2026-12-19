package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserContent;
import java.io.PrintWriter;
import java.util.List;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Turns agent events into appended lines: assistant text as it streams, one line per tool call, and errors.
 * Text is printed a whole line at a time so the same output can later go above an active prompt.
 */
final class EventPrinter {

    /** Longest tool argument summary on a tool line. */
    private static final int MAX_ARGS = 80;

    private final Consumer<String> lines;
    private final StringBuilder pending = new StringBuilder();

    EventPrinter(PrintWriter out) {
        this(line -> {
            out.println(line);
            out.flush();
        });
    }

    EventPrinter(Consumer<String> lines) {
        this.lines = lines;
    }

    void accept(AgentEvent event) {
        switch (event) {
            case AgentEvent.MessageUpdate(var message, AssistantEvent.TextDelta delta) -> text(delta.delta());
            case AgentEvent.MessageEnd(LlmMessage(AssistantMessage message)) -> assistantEnd(message);
            case AgentEvent.ToolExecutionStart start -> lines.accept("● " + start.toolName() + "  "
                    + summary(start.args()));
            case AgentEvent.ToolExecutionEnd end -> {
                if (end.isError()) {
                    lines.accept("  ✗ " + firstLine(text(end.result().content())));
                }
            }
            case AgentEvent.AgentEnd end -> lines.accept("");
            default -> { }
        }
    }

    private void text(String delta) {
        pending.append(delta);
        for (int newline = pending.indexOf("\n"); newline >= 0; newline = pending.indexOf("\n")) {
            lines.accept(pending.substring(0, newline));
            pending.delete(0, newline + 1);
        }
    }

    private void assistantEnd(AssistantMessage message) {
        if (!pending.isEmpty()) {
            lines.accept(pending.toString());
            pending.setLength(0);
        }
        if (message.stopReason() == StopReason.ERROR) {
            lines.accept("Error: " + (message.errorMessage() == null ? "request failed" : message.errorMessage()));
        } else if (message.stopReason() == StopReason.ABORTED) {
            lines.accept("Aborted");
        } else if (message.stopReason() == StopReason.LENGTH) {
            lines.accept("Response was truncated: the model reached its output token limit.");
        }
    }

    /** The arguments on one line, shortened: a single string argument is shown as is, others as JSON. */
    static String summary(JsonNode args) {
        @Nullable JsonNode only = args.size() == 1 ? args.iterator().next() : null;
        String text = only != null && only.isString() ? only.asString() : args.toString();
        String line = firstLine(text);
        return line.length() > MAX_ARGS ? line.substring(0, MAX_ARGS - 1) + "…" : line;
    }

    private static String text(List<UserContent> content) {
        var text = new StringBuilder();
        for (UserContent block : content) {
            if (block instanceof TextContent t) {
                text.append(t.text());
            }
        }
        return text.toString();
    }

    private static String firstLine(String text) {
        int newline = text.indexOf('\n');
        return newline < 0 ? text : text.substring(0, newline) + " …";
    }
}
