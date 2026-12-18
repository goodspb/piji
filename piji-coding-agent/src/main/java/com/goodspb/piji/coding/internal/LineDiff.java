package com.goodspb.piji.coding.internal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Line diffs of an edit: a display diff with line numbers, as Pi's {@code formatDisplayDiff}, and a standard
 * unified patch, as the {@code diff} package's {@code createTwoFilesPatch}. Lines are compared with their line
 * feeds, using Myers' algorithm on the part between the common first and last lines.
 *
 * @param diff the display diff: {@code +12 line}, {@code -12 line}, context lines and {@code ...} for skipped runs
 * @param patch the unified patch
 * @param firstChangedLine the first changed line in the new text, from 1, or {@code null} if nothing changed
 */
public record LineDiff(String diff, String patch, @Nullable Integer firstChangedLine) {

    /** Context lines around changes, as Pi. */
    static final int CONTEXT = 4;

    /** Above this many differing lines Myers' algorithm is skipped: the region shows as removed, then added. */
    static final int MYERS_LIMIT = 2000;

    enum Kind { EQUAL, DELETE, INSERT }

    /** One line of the edit script; {@code line} keeps its line feed, if it has one. */
    record Op(Kind kind, String line) {}

    /**
     * Diffs two texts.
     *
     * @param path the path for the patch headers
     * @param oldText the text before
     * @param newText the text after
     * @return both diffs
     */
    public static LineDiff of(String path, String oldText, String newText) {
        List<Op> ops = script(lines(oldText), lines(newText));
        int width = String.valueOf(Math.max(countLines(oldText), countLines(newText))).length();
        var display = new DisplayDiff(width);
        display.format(ops);
        return new LineDiff(String.join("\n", display.output), UnifiedPatch.format(path, ops), display.firstChangedLine);
    }

    /** Splits text into lines that keep their line feeds, as the {@code diff} package does. */
    static List<String> lines(String text) {
        var lines = new ArrayList<String>();
        int start = 0;
        while (start < text.length()) {
            int feed = text.indexOf('\n', start);
            int end = feed < 0 ? text.length() : feed + 1;
            lines.add(text.substring(start, end));
            start = end;
        }
        return lines;
    }

    private static int countLines(String text) {
        int count = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    /** The edit script turning {@code a} into {@code b}. */
    static List<Op> script(List<String> a, List<String> b) {
        int prefix = 0;
        while (prefix < a.size() && prefix < b.size() && a.get(prefix).equals(b.get(prefix))) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < a.size() - prefix && suffix < b.size() - prefix
                && a.get(a.size() - 1 - suffix).equals(b.get(b.size() - 1 - suffix))) {
            suffix++;
        }
        var ops = new ArrayList<Op>();
        a.subList(0, prefix).forEach(line -> ops.add(new Op(Kind.EQUAL, line)));
        List<String> midA = a.subList(prefix, a.size() - suffix);
        List<String> midB = b.subList(prefix, b.size() - suffix);
        if (midA.size() + midB.size() > MYERS_LIMIT) {
            midA.forEach(line -> ops.add(new Op(Kind.DELETE, line)));
            midB.forEach(line -> ops.add(new Op(Kind.INSERT, line)));
        } else {
            ops.addAll(myers(midA, midB));
        }
        a.subList(a.size() - suffix, a.size()).forEach(line -> ops.add(new Op(Kind.EQUAL, line)));
        return ops;
    }

    /** Myers' greedy diff with a stored trace, deletions before insertions within a change. */
    private static List<Op> myers(List<String> a, List<String> b) {
        int n = a.size();
        int m = b.size();
        int max = n + m;
        int offset = max + 1;
        int[] v = new int[2 * max + 3];
        var trace = new ArrayList<int[]>();
        outer:
        for (int d = 0; d <= max; d++) {
            trace.add(v.clone());
            for (int k = -d; k <= d; k += 2) {
                int x = k == -d || (k != d && v[k - 1 + offset] < v[k + 1 + offset])
                        ? v[k + 1 + offset]
                        : v[k - 1 + offset] + 1;
                int y = x - k;
                while (x < n && y < m && a.get(x).equals(b.get(y))) {
                    x++;
                    y++;
                }
                v[k + offset] = x;
                if (x >= n && y >= m) {
                    break outer;
                }
            }
        }
        var reversed = new ArrayList<Op>();
        int x = n;
        int y = m;
        for (int d = trace.size() - 1; d >= 0; d--) {
            int[] previous = trace.get(d);
            int k = x - y;
            int prevK = k == -d || (k != d && previous[k - 1 + offset] < previous[k + 1 + offset]) ? k + 1 : k - 1;
            int prevX = previous[prevK + offset];
            int prevY = prevX - prevK;
            while (x > prevX && y > prevY) {
                reversed.add(new Op(Kind.EQUAL, a.get(--x)));
                y--;
            }
            if (d > 0) {
                if (x == prevX) {
                    reversed.add(new Op(Kind.INSERT, b.get(--y)));
                } else {
                    reversed.add(new Op(Kind.DELETE, a.get(--x)));
                }
            }
        }
        Collections.reverse(reversed);
        return reorder(reversed);
    }

    /** Puts deletions before insertions inside each change, as the {@code diff} package shows them. */
    private static List<Op> reorder(List<Op> ops) {
        var result = new ArrayList<Op>(ops.size());
        var inserts = new ArrayList<Op>();
        for (Op op : ops) {
            switch (op.kind()) {
                case INSERT -> inserts.add(op);
                case DELETE -> result.add(op);
                case EQUAL -> {
                    result.addAll(inserts);
                    inserts.clear();
                    result.add(op);
                }
            }
        }
        result.addAll(inserts);
        return result;
    }

    private static String strip(String line) {
        return line.endsWith("\n") ? line.substring(0, line.length() - 1) : line;
    }

    /** A port of Pi's {@code formatDisplayDiff}, over runs of equal kind. */
    private static final class DisplayDiff {
        private final int width;
        private final List<String> output = new ArrayList<>();
        private @Nullable Integer firstChangedLine;
        private int oldLine = 1;
        private int newLine = 1;

        DisplayDiff(int width) {
            this.width = width;
        }

        void format(List<Op> ops) {
            List<List<Op>> runs = runs(ops);
            boolean lastWasChange = false;
            for (int i = 0; i < runs.size(); i++) {
                List<Op> run = runs.get(i);
                Kind kind = run.getFirst().kind();
                if (kind != Kind.EQUAL) {
                    if (firstChangedLine == null) {
                        firstChangedLine = newLine;
                    }
                    for (Op op : run) {
                        if (kind == Kind.INSERT) {
                            output.add("+" + number(newLine++) + " " + strip(op.line()));
                        } else {
                            output.add("-" + number(oldLine++) + " " + strip(op.line()));
                        }
                    }
                    lastWasChange = true;
                    continue;
                }
                boolean trailingChange = i < runs.size() - 1;
                context(run, lastWasChange, trailingChange);
                lastWasChange = false;
            }
        }

        private void context(List<Op> run, boolean leadingChange, boolean trailingChange) {
            int size = run.size();
            if (leadingChange && trailingChange) {
                if (size <= CONTEXT * 2) {
                    show(run, 0, size);
                } else {
                    show(run, 0, CONTEXT);
                    skip(size - 2 * CONTEXT);
                    show(run, size - CONTEXT, size);
                }
            } else if (leadingChange) {
                int shown = Math.min(CONTEXT, size);
                show(run, 0, shown);
                if (size > shown) {
                    skip(size - shown);
                }
            } else if (trailingChange) {
                int skipped = Math.max(0, size - CONTEXT);
                if (skipped > 0) {
                    skip(skipped);
                }
                show(run, skipped, size);
            } else {
                oldLine += size;
                newLine += size;
            }
        }

        private void show(List<Op> run, int from, int to) {
            for (Op op : run.subList(from, to)) {
                output.add(" " + number(oldLine) + " " + strip(op.line()));
                oldLine++;
                newLine++;
            }
        }

        private void skip(int lines) {
            output.add(" " + " ".repeat(width) + " ...");
            oldLine += lines;
            newLine += lines;
        }

        private String number(int line) {
            String text = String.valueOf(line);
            return " ".repeat(Math.max(0, width - text.length())) + text;
        }

        private static List<List<Op>> runs(List<Op> ops) {
            var runs = new ArrayList<List<Op>>();
            for (Op op : ops) {
                if (runs.isEmpty() || runs.getLast().getFirst().kind() != op.kind()) {
                    runs.add(new ArrayList<>());
                }
                runs.getLast().add(op);
            }
            return runs;
        }
    }

    /** Unified patch output with file headers only, as {@code createTwoFilesPatch} with FILE_HEADERS_ONLY. */
    private static final class UnifiedPatch {

        static String format(String path, List<Op> ops) {
            var out = new ArrayList<String>();
            out.add("--- " + path);
            out.add("+++ " + path);
            List<Integer> changes = new ArrayList<>();
            for (int i = 0; i < ops.size(); i++) {
                if (ops.get(i).kind() != Kind.EQUAL) {
                    changes.add(i);
                }
            }
            int c = 0;
            while (c < changes.size()) {
                int first = changes.get(c);
                int last = first;
                while (c + 1 < changes.size() && changes.get(c + 1) - last - 1 <= 2 * CONTEXT) {
                    last = changes.get(++c);
                }
                c++;
                hunk(out, ops, Math.max(0, first - CONTEXT), Math.min(ops.size(), last + CONTEXT + 1));
            }
            return String.join("\n", out) + "\n";
        }

        private static void hunk(List<String> out, List<Op> ops, int from, int to) {
            int oldStart = 1;
            int newStart = 1;
            for (Op op : ops.subList(0, from)) {
                if (op.kind() != Kind.INSERT) {
                    oldStart++;
                }
                if (op.kind() != Kind.DELETE) {
                    newStart++;
                }
            }
            int oldCount = 0;
            int newCount = 0;
            var body = new ArrayList<String>();
            for (Op op : ops.subList(from, to)) {
                char sign = switch (op.kind()) {
                    case EQUAL -> ' ';
                    case DELETE -> '-';
                    case INSERT -> '+';
                };
                oldCount += op.kind() != Kind.INSERT ? 1 : 0;
                newCount += op.kind() != Kind.DELETE ? 1 : 0;
                body.add(sign + strip(op.line()));
                if (!op.line().endsWith("\n")) {
                    body.add("\\ No newline at end of file");
                }
            }
            out.add("@@ -" + (oldCount == 0 ? oldStart - 1 : oldStart) + "," + oldCount
                    + " +" + (newCount == 0 ? newStart - 1 : newStart) + "," + newCount + " @@");
            out.addAll(body);
        }
    }
}
