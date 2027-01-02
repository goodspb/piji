package com.goodspb.piji.cli;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.jline.utils.AttributedCharSequence;
import org.jline.utils.AttributedString;
import org.jline.utils.WCWidth;

/**
 * Lays out a Markdown table in a box, after pi-tui's {@code renderTable}: columns are as wide as their text when
 * the table fits, and otherwise shrink and wrap their cells, between words where possible. Widths are counted in
 * terminal columns, so wide characters and emoji line up. As in Pi, the alignment colons are ignored.
 */
final class MarkdownTable {

    private static final Pattern DELIMITER = Pattern.compile("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?\\s*$");
    private static final Pattern CELL_BORDER = Pattern.compile("(?<!\\\\)\\|");
    private static final Pattern CLUSTER = Pattern.compile("\\X");
    /** Longer words may be broken to fit the table. */
    private static final int MAX_WORD = 30;
    private static final int WIDE = 2;

    /** A piece of a cell that is kept on one line: a space, a wide character, or a run of narrow ones. */
    private record Unit(int start, int end, int width, boolean space) {
    }

    private MarkdownTable() {
    }

    /**
     * Whether a line is the delimiter row that makes the line before it a table header.
     *
     * @param header the line before
     * @param line the line
     * @return whether the two start a table
     */
    static boolean starts(String header, String line) {
        return DELIMITER.matcher(line).matches() && cells(header).size() == cells(line).size();
    }

    /**
     * Splits a row into its cells, without the outer pipes; {@code \|} is a pipe inside a cell.
     *
     * @param row the source line
     * @return the cells, stripped
     */
    static List<String> cells(String row) {
        String inner = row.strip();
        inner = inner.startsWith("|") ? inner.substring(1) : inner;
        inner = inner.endsWith("|") && !inner.endsWith("\\|") ? inner.substring(0, inner.length() - 1) : inner;
        return CELL_BORDER.splitAsStream(inner)
                .map(cell -> cell.replace("\\|", "|").replace('\t', ' ').strip()).toList();
    }

    /**
     * Lays out a table.
     *
     * @param theme the styles
     * @param rows the styled cells, the header first; short rows are filled up and long ones cut to the header
     * @param indent the columns to leave empty before the table
     * @param width the terminal width in columns
     * @return the lines, or none if the table cannot fit
     */
    static List<String> render(Theme theme, List<List<String>> rows, int indent, int width) {
        int columns = rows.getFirst().size();
        int available = width - indent - (3 * columns + 1);
        if (available < WIDE * columns) {
            return List.of();
        }
        List<List<AttributedString>> cells = IntStream.range(0, rows.size()).mapToObj(row ->
                IntStream.range(0, columns).mapToObj(column -> {
                    String text = column < rows.get(row).size() ? rows.get(row).get(column) : "";
                    return AttributedString.fromAnsi(row == 0 ? theme.bold(text) : text);
                }).toList()).toList();
        List<Integer> widths = widths(cells, columns, available);

        String left = " ".repeat(indent);
        var lines = new ArrayList<String>();
        lines.add(border(widths, left + "┌─", "─┬─", "─┐"));
        for (int row = 0; row < cells.size(); row++) {
            if (row > 0) {
                lines.add(border(widths, left + "├─", "─┼─", "─┤"));
            }
            lines.addAll(row(theme, cells.get(row), widths, indent));
        }
        lines.add(border(widths, left + "└─", "─┴─", "─┘"));
        return List.copyOf(lines);
    }

    private static String border(List<Integer> widths, String left, String middle, String right) {
        return widths.stream().map("─"::repeat).collect(Collectors.joining(middle, left, right));
    }

    private static List<String> row(Theme theme, List<AttributedString> cells, List<Integer> widths, int indent) {
        List<List<AttributedString>> wrapped = IntStream.range(0, cells.size())
                .mapToObj(column -> wrap(cells.get(column), widths.get(column))).toList();
        int height = wrapped.stream().mapToInt(List::size).max().orElse(0);
        return IntStream.range(0, height).mapToObj(line -> {
            var out = new StringBuilder(" ".repeat(indent)).append("│ ");
            int end = indent + 2;
            for (int column = 0; column < cells.size(); column++) {
                List<AttributedString> cell = wrapped.get(column);
                AttributedString text = line < cell.size() ? cell.get(line) : AttributedString.EMPTY;
                end += widths.get(column);
                out.append(ansi(theme, text)).append(pad(theme, widths.get(column) - width(text.toString()), end));
                out.append(column < cells.size() - 1 ? " │ " : " │");
                end += 3;
            }
            return out.toString();
        }).toList();
    }

    /**
     * Fills a cell up to its end. Terminals disagree on how wide many emoji are, so where escapes are allowed the
     * cursor is moved to the column itself, and the border lines up however wide the text turned out.
     */
    private static String pad(Theme theme, int missing, int end) {
        return theme.color() ? "\u001b[" + (end + 1) + "G" : " ".repeat(Math.max(0, missing));
    }

    private static String ansi(Theme theme, AttributedString text) {
        return theme.color() ? text.toAnsi(AttributedCharSequence.TRUE_COLORS, AttributedCharSequence.ForceMode.None)
                : text.toString();
    }

    /** Column widths: room for the longest word of each column first, then for whole cells. */
    private static List<Integer> widths(List<List<AttributedString>> cells, int columns, int available) {
        List<Integer> words = IntStream.range(0, columns).mapToObj(column -> cells.stream()
                .flatMap(row -> units(row.get(column).toString()).stream())
                .mapToInt(unit -> Math.min(unit.width(), MAX_WORD)).max().orElse(1)).toList();
        List<Integer> full = IntStream.range(0, columns).mapToObj(column -> cells.stream()
                .mapToInt(row -> width(row.get(column).toString())).max().orElse(1)).toList();
        return grow(grow(Collections.nCopies(columns, 1), words, available), full, available);
    }

    /** Widens the narrowest columns first, each up to its target, while there is room. */
    private static List<Integer> grow(List<Integer> widths, List<Integer> targets, int available) {
        var grown = new ArrayList<>(widths);
        for (int room = available - widths.stream().mapToInt(Integer::intValue).sum(); room > 0; room--) {
            int narrowest = -1;
            for (int i = 0; i < grown.size(); i++) {
                if (grown.get(i) < targets.get(i) && (narrowest < 0 || grown.get(i) < grown.get(narrowest))) {
                    narrowest = i;
                }
            }
            if (narrowest < 0) {
                break;
            }
            grown.set(narrowest, grown.get(narrowest) + 1);
        }
        return List.copyOf(grown);
    }

    private static List<AttributedString> wrap(AttributedString text, int width) {
        String plain = text.toString();
        List<Unit> units = units(plain).stream()
                .flatMap(unit -> unit.width() > width ? clusters(plain, unit.start(), unit.end()).stream()
                        : Stream.of(unit)).toList();
        var lines = new ArrayList<AttributedString>();
        int start = 0;
        int end = 0;
        int used = 0;
        for (Unit unit : units) {
            if (used + unit.width() > width && end > start) {
                lines.add(text.subSequence(start, end));
                start = unit.start();
                end = start;
                used = 0;
            }
            if (!unit.space()) {
                end = unit.end();
                used += unit.width();
            } else if (end > start) {
                // Counted, but kept only if more text follows on the same line.
                used += unit.width();
            } else {
                start = unit.end();
                end = start;
            }
        }
        if (end > start || lines.isEmpty()) {
            lines.add(text.subSequence(start, end));
        }
        return List.copyOf(lines);
    }

    /** Splits text where a line may break: around spaces and wide characters, which need no space between them. */
    private static List<Unit> units(String text) {
        var units = new ArrayList<Unit>();
        int start = 0;
        int width = 0;
        for (Unit cluster : clusters(text, 0, text.length())) {
            if (!cluster.space() && cluster.width() < WIDE) {
                width += cluster.width();
                continue;
            }
            if (cluster.start() > start) {
                units.add(new Unit(start, cluster.start(), width, false));
            }
            units.add(cluster);
            start = cluster.end();
            width = 0;
        }
        if (start < text.length()) {
            units.add(new Unit(start, text.length(), width, false));
        }
        return List.copyOf(units);
    }

    /** The characters of a part of a text as the reader sees them, each with its marks and joined emoji. */
    private static List<Unit> clusters(String text, int from, int to) {
        return CLUSTER.matcher(text).region(from, to).results().map(MarkdownTable::cluster).toList();
    }

    private static Unit cluster(MatchResult match) {
        String cluster = match.group();
        int width = Math.max(0, WCWidth.wcwidthForGraphemeCluster(cluster, 0));
        return new Unit(match.start(), match.end(), width, cluster.isBlank());
    }

    private static int width(String text) {
        return clusters(text, 0, text.length()).stream().mapToInt(Unit::width).sum();
    }
}
