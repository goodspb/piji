package com.goodspb.piji.cli;

import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserContent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Renders one finished tool call, after Pi's tool renderers: a title line, then the output, collapsed unless
 * expanded. Collapsed, bash shows its last 5 lines, read shows nothing, write shows the first 10 lines of what
 * it wrote, edit always shows its whole diff, and other tools show their first 10 lines.
 */
final class ToolBlock {

    /** Output lines are indented under the title. */
    static final String INDENT = "  ";

    private static final int BASH_PREVIEW = 5;
    private static final int PREVIEW = 10;
    private static final int MAX_TITLE = 80;
    private static final String EXPAND = "ctrl+o to expand";

    /**
     * A rendered block.
     *
     * @param lines the lines to print
     * @param collapsed whether some output was left out, so expanding would show more
     */
    record Rendered(List<String> lines, boolean collapsed) {}

    /**
     * A finished tool call, as the events report it.
     *
     * @param name the tool name
     * @param args the arguments
     * @param result the result
     * @param isError whether the call failed
     */
    record Call(String name, JsonNode args, ToolResult result, boolean isError) {}

    private final Theme theme;

    ToolBlock(Theme theme) {
        this.theme = theme;
    }

    Rendered render(Call call, boolean expanded) {
        var lines = new ArrayList<String>();
        lines.add(title(call.name(), call.args()));
        boolean collapsed = switch (call.name()) {
            case "bash" -> bash(call, expanded, lines);
            case "read" -> !call.isError() ? read(call, expanded, lines) : head(call, expanded, lines);
            case "write" -> !call.isError() ? write(call, expanded, lines) : head(call, expanded, lines);
            case "edit" -> edit(call, expanded, lines);
            default -> head(call, expanded, lines);
        };
        return new Rendered(List.copyOf(lines), collapsed);
    }

    /** The title line: {@code ● name  summary}. */
    String title(String name, JsonNode args) {
        return theme.bold("● " + name) + "  " + summary(name, args);
    }

    /** The summary after the tool name: the command or path for built-in tools, else the arguments. */
    static String summary(String name, JsonNode args) {
        String text = switch (name) {
            case "bash" -> string(args, "command");
            case "read" -> string(args, "path") + range(args);
            case "write", "edit" -> string(args, "path");
            default -> null;
        };
        if (text == null) {
            @Nullable JsonNode only = args.size() == 1 ? args.iterator().next() : null;
            text = only != null && only.isString() ? only.asString() : args.toString();
        }
        int newline = text.indexOf('\n');
        String line = newline < 0 ? text : text.substring(0, newline) + " …";
        return line.length() > MAX_TITLE ? line.substring(0, MAX_TITLE - 1) + "…" : line;
    }

    private boolean bash(Call call, boolean expanded, List<String> lines) {
        String output = text(call.result()).strip();
        @Nullable JsonNode details = call.result().details();
        String fullPath = details == null ? null : string(details, "fullOutputPath");
        String fullError = details == null ? null : string(details, "fullOutputError");
        // The footer for the model names the saved file; the warning below says the same.
        String marker = fullPath != null ? fullPath : fullError;
        int footer = output.lastIndexOf("\n\n[");
        if (marker != null && output.endsWith("]") && footer >= 0 && output.substring(footer).contains(marker)) {
            output = output.substring(0, footer).stripTrailing();
        }
        boolean collapsed = false;
        if (!output.isEmpty()) {
            List<String> all = Arrays.asList(output.split("\n", -1));
            int hidden = expanded ? 0 : Math.max(0, all.size() - BASH_PREVIEW);
            if (hidden > 0) {
                lines.add(INDENT + theme.muted("... (" + hidden + " earlier lines, " + EXPAND + ")"));
                collapsed = true;
            }
            for (String line : all.subList(hidden, all.size())) {
                lines.add(INDENT + output(call, line));
            }
        }
        List<String> warnings = new ArrayList<>();
        if (fullPath != null) {
            warnings.add("Full output: " + fullPath);
        } else if (fullError != null) {
            warnings.add("Could not save the full output: " + fullError);
        }
        // BashTool records truncation only when the output was truncated.
        JsonNode truncation = details == null ? null : details.get("truncation");
        if (truncation != null && truncation.isObject()) {
            warnings.add("lines".equals(truncation.path("truncatedBy").asString(""))
                    ? "Truncated: showing " + truncation.path("outputLines").asInt() + " of "
                            + truncation.path("totalLines").asInt() + " lines"
                    : "Truncated: " + truncation.path("outputLines").asInt() + " lines shown");
        }
        if (!warnings.isEmpty()) {
            lines.add(INDENT + theme.warning("[" + String.join(". ", warnings) + "]"));
        }
        return collapsed;
    }

    private boolean read(Call call, boolean expanded, List<String> lines) {
        if (!expanded) {
            return !text(call.result()).isEmpty();
        }
        for (String line : trimTrailingEmpty(text(call.result()).split("\n", -1))) {
            lines.add(INDENT + theme.muted(line));
        }
        return false;
    }

    private boolean write(Call call, boolean expanded, List<String> lines) {
        String content = string(call.args(), "content");
        return content != null && preview(trimTrailingEmpty(content.split("\n", -1)), expanded, lines, false);
    }

    private boolean edit(Call call, boolean expanded, List<String> lines) {
        @Nullable JsonNode details = call.result().details();
        String diff = details == null ? null : string(details, "diff");
        if (call.isError() || diff == null) {
            return head(call, expanded, lines);
        }
        for (String line : diff.split("\n", -1)) {
            lines.add(INDENT + diffLine(line));
        }
        return false;
    }

    private boolean head(Call call, boolean expanded, List<String> lines) {
        String text = text(call.result());
        return !text.isEmpty() && preview(trimTrailingEmpty(text.split("\n", -1)), expanded, lines, call.isError());
    }

    private boolean preview(List<String> all, boolean expanded, List<String> lines, boolean error) {
        int shown = expanded ? all.size() : Math.min(all.size(), PREVIEW);
        for (String line : all.subList(0, shown)) {
            lines.add(INDENT + (error ? theme.error(line) : theme.muted(line)));
        }
        int remaining = all.size() - shown;
        if (remaining > 0) {
            lines.add(INDENT + theme.muted("... (" + remaining + " more lines, " + EXPAND + ")"));
        }
        return remaining > 0;
    }

    /** A line of Pi's display diff: {@code +12 text}, {@code -12 text}, context or {@code ...}. */
    private String diffLine(String line) {
        if (line.startsWith("+")) {
            return theme.green(line);
        }
        if (line.startsWith("-")) {
            return theme.error(line);
        }
        return theme.muted(line);
    }

    private String output(Call call, String line) {
        return call.isError() ? theme.error(line) : theme.muted(line);
    }

    private static List<String> trimTrailingEmpty(String[] lines) {
        int end = lines.length;
        while (end > 0 && lines[end - 1].isEmpty()) {
            end--;
        }
        return Arrays.asList(lines).subList(0, end);
    }

    /** Pi's read range: {@code :start} or {@code :start-end}, from offset and limit. */
    private static String range(JsonNode args) {
        JsonNode offset = args.get("offset");
        JsonNode limit = args.get("limit");
        if ((offset == null || !offset.isNumber()) && (limit == null || !limit.isNumber())) {
            return "";
        }
        int start = offset != null && offset.isNumber() ? offset.asInt() : 1;
        return limit != null && limit.isNumber() ? ":" + start + "-" + (start + limit.asInt() - 1) : ":" + start;
    }

    private static @Nullable String string(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() ? value.asString() : null;
    }

    static String text(ToolResult result) {
        var text = new StringBuilder();
        for (UserContent block : result.content()) {
            if (block instanceof TextContent t) {
                text.append(t.text());
            }
        }
        return text.toString();
    }
}
