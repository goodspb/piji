package com.goodspb.piji.cli;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Renders Markdown one line at a time as it streams, after pi-tui's {@code Markdown} component: headings in
 * bold (level 1 also underlined, levels 1 and 2 without the hashes), fenced code blocks between muted fences
 * with their lines indented, list bullets, block quotes, rules, tables, and inline bold, italic, code,
 * strikethrough and links. Fences and tables carry state from one line to the next; everything else is decided per
 * line. A table is held back until it ends, since its column widths depend on every row, and a line with a pipe
 * until the next line shows whether it is a table header.
 */
final class MarkdownLines {

    private static final Pattern FENCE = Pattern.compile("^\\s*(`{3,}|~{3,})\\s*(\\S*).*$");
    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.*?)\\s*#*\\s*$");
    private static final Pattern RULE = Pattern.compile("^\\s*([-*_])(\\s*\\1){2,}\\s*$");
    private static final Pattern QUOTE = Pattern.compile("^\\s*>\\s?(.*)$");
    private static final Pattern LIST = Pattern.compile("^(\\s*)([-*+]|\\d{1,9}[.)])\\s+(.*)$");
    private static final Pattern TASK = Pattern.compile("^\\[([ xX])]\\s+(.*)$");
    private static final String CODE_INDENT = "  ";
    private static final int MAX_RULE = 80;
    private static final int DEFAULT_WIDTH = 80;

    private final Theme theme;
    private final IntSupplier width;
    private String fence = "";
    /** A line that is a table header if a delimiter row follows. */
    private @Nullable String header;
    /** The source lines of the table in progress: the header, the delimiter row and the rows so far. */
    private List<String> table = List.of();

    MarkdownLines(Theme theme, IntSupplier width) {
        this.theme = theme;
        this.width = width;
    }

    /** Forgets an unclosed code block and lines held back, for the next message. */
    void reset() {
        fence = "";
        header = null;
        table = List.of();
    }

    /**
     * Renders a whole text, apart from the one being streamed.
     *
     * @param text the source text
     * @return the lines to print
     */
    List<String> document(String text) {
        var lines = new MarkdownLines(theme, width);
        var rendered = new ArrayList<String>();
        text.lines().forEach(line -> rendered.addAll(lines.render(line)));
        rendered.addAll(lines.flush());
        return List.copyOf(rendered);
    }

    /**
     * Renders one source line.
     *
     * @param line a line without its line break
     * @return the lines to print, none while the line is held back
     */
    List<String> render(String line) {
        if (!table.isEmpty() && continuesTable(line)) {
            table = append(table, line);
            return List.of();
        }
        if (header != null && MarkdownTable.starts(header, line)) {
            table = List.of(header, line);
            header = null;
            return List.of();
        }
        List<String> held = flush();
        if (fence.isEmpty() && line.contains("|") && continuesTable(line)) {
            header = line;
            return held;
        }
        return append(held, single(line));
    }

    /**
     * Ends the table in progress, if any, at the end of a text.
     *
     * @return the lines that were held back
     */
    List<String> flush() {
        List<String> lines = header != null ? List.of(inline(header)) : table.isEmpty() ? List.of() : table();
        header = null;
        table = List.of();
        return lines;
    }

    /** As in GitHub's Markdown, a table ends at a blank line or where another block starts. */
    private static boolean continuesTable(String line) {
        return !line.isBlank() && Stream.of(FENCE, HEADING, RULE, QUOTE, LIST)
                .noneMatch(block -> block.matcher(line).matches());
    }

    private List<String> table() {
        String first = table.getFirst().replace("\t", "    ");
        int indent = first.length() - first.stripLeading().length();
        int columns = width.getAsInt() <= 0 ? DEFAULT_WIDTH : width.getAsInt();
        List<List<String>> rows = Stream.concat(Stream.of(first), table.stream().skip(2))
                .map(row -> MarkdownTable.cells(row).stream().map(this::inline).toList()).toList();
        List<String> lines = MarkdownTable.render(theme, rows, indent, columns);
        return lines.isEmpty() ? table : lines;
    }

    private static List<String> append(List<String> lines, String line) {
        var all = new ArrayList<>(lines);
        all.add(line);
        return List.copyOf(all);
    }

    private String single(String line) {
        Matcher fenceLine = FENCE.matcher(line);
        if (!fence.isEmpty()) {
            if (fenceLine.matches() && fenceLine.group(2).isEmpty() && closes(fenceLine.group(1))) {
                fence = "";
                return theme.muted("```");
            }
            return CODE_INDENT + theme.green(line);
        }
        if (fenceLine.matches()) {
            fence = fenceLine.group(1);
            return theme.muted("```" + fenceLine.group(2));
        }
        return block(line);
    }

    private boolean closes(String marker) {
        return marker.charAt(0) == fence.charAt(0) && marker.length() >= fence.length();
    }

    private String block(String line) {
        Matcher heading = HEADING.matcher(line);
        if (heading.matches()) {
            int level = heading.group(1).length();
            String text = inline(heading.group(2));
            String styled = level >= 3 ? heading.group(1) + " " + text : text;
            return level == 1 ? theme.heading(theme.bold(theme.underline(styled))) : theme.heading(theme.bold(styled));
        }
        if (RULE.matcher(line).matches()) {
            int columns = width.getAsInt();
            return theme.muted("─".repeat(columns <= 0 ? MAX_RULE : Math.min(columns, MAX_RULE)));
        }
        Matcher quote = QUOTE.matcher(line);
        if (quote.matches()) {
            return theme.muted("│ ") + theme.italic(theme.muted(inline(quote.group(1))));
        }
        Matcher item = LIST.matcher(line);
        if (item.matches()) {
            String marker = Character.isDigit(item.group(2).charAt(0)) ? item.group(2) : "-";
            String rest = item.group(3);
            Matcher task = TASK.matcher(rest);
            if (task.matches()) {
                marker += " [" + (task.group(1).isBlank() ? " " : "x") + "]";
                rest = task.group(2);
            }
            return item.group(1) + theme.accent(marker) + " " + inline(rest);
        }
        return inline(line);
    }

    /** Inline spans. Code spans are taken first, so nothing inside them is styled. */
    String inline(String text) {
        var out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            int end = span(text, i, out);
            if (end > i) {
                i = end;
            } else {
                out.append(text.charAt(i));
                i++;
            }
        }
        return out.toString();
    }

    /** Appends the span that starts at {@code i}, if any, and returns where it ends, or {@code i} if none. */
    private int span(String text, int i, StringBuilder out) {
        char c = text.charAt(i);
        if (c == '`') {
            int ticks = run(text, i, '`');
            int close = text.indexOf("`".repeat(ticks), i + ticks);
            if (close > i + ticks) {
                out.append(theme.accent(text.substring(i + ticks, close).strip()));
                return close + ticks;
            }
            return i;
        }
        if ((c == '*' || c == '_') && text.startsWith(String.valueOf(c).repeat(2), i)) {
            return delimited(text, i, String.valueOf(c).repeat(2), out, theme::bold);
        }
        if (c == '~' && text.startsWith("~~", i)) {
            return delimited(text, i, "~~", out, theme::strike);
        }
        if (c == '*' || (c == '_' && (i == 0 || !Character.isLetterOrDigit(text.charAt(i - 1))))) {
            return delimited(text, i, String.valueOf(c), out, theme::italic);
        }
        if (c == '[') {
            return link(text, i, out);
        }
        return i;
    }

    private int delimited(String text, int i, String marker, StringBuilder out, UnaryOperator<String> style) {
        int start = i + marker.length();
        if (start >= text.length() || Character.isWhitespace(text.charAt(start))) {
            return i;
        }
        int close = text.indexOf(marker, start + 1);
        while (close > 0 && Character.isWhitespace(text.charAt(close - 1))) {
            close = text.indexOf(marker, close + 1);
        }
        if (close < 0) {
            return i;
        }
        out.append(style.apply(inline(text.substring(start, close))));
        return close + marker.length();
    }

    private int link(String text, int i, StringBuilder out) {
        int closeLabel = text.indexOf("](", i + 1);
        int closeUrl = closeLabel < 0 ? -1 : text.indexOf(')', closeLabel + 2);
        if (closeUrl < 0) {
            return i;
        }
        String label = text.substring(i + 1, closeLabel);
        String url = text.substring(closeLabel + 2, closeUrl);
        out.append(theme.link(theme.underline(inline(label))));
        if (!url.equals(label) && !url.equals("mailto:" + label)) {
            out.append(theme.muted(" (" + url + ")"));
        }
        return closeUrl + 1;
    }

    private static int run(String text, int i, char c) {
        int end = i;
        while (end < text.length() && text.charAt(end) == c) {
            end++;
        }
        return end - i;
    }
}
