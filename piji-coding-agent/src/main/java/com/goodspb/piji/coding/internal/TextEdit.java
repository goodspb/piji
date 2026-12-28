package com.goodspb.piji.coding.internal;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Finds and applies exact text replacements, a port of Pi's {@code edit-diff.ts}. All edits of a call are matched
 * against the same text, so none sees what another one changed, and their order does not matter.
 *
 * <p>Matching works on text with LF line endings. An exact match is tried first; failing that, a fuzzy match
 * ignores trailing whitespace, Unicode compatibility forms, smart quotes, dashes and special spaces. If any edit
 * needs a fuzzy match, whole lines are replaced, so the lines the edits touch take their normalized form.
 */
public final class TextEdit {

    private static final Pattern SINGLE_QUOTES = Pattern.compile("[\u2018\u2019\u201A\u201B]");
    private static final Pattern DOUBLE_QUOTES = Pattern.compile("[\u201C\u201D\u201E\u201F]");
    private static final Pattern DASHES = Pattern.compile("[\u2010\u2011\u2012\u2013\u2014\u2015\u2212]");
    private static final Pattern SPACES = Pattern.compile("[\u00A0\u2002-\u200A\u202F\u205F\u3000]");

    /** Ends the messages for calls with several edits, so the model does not think the others went through. */
    private static final String NONE = " None of the edits were applied.";

    private TextEdit() {}

    /** A failed edit; the message is meant for the model. */
    public static final class EditException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        EditException(String message) {
            super(message);
        }
    }

    /**
     * What the model asked for.
     *
     * @param oldText the text to replace
     * @param newText the text to put in its place
     */
    public record Edit(String oldText, String newText) {}

    /**
     * A replacement in LF text.
     *
     * @param index where the replaced range starts
     * @param length the replaced range's length
     * @param newText the text put in its place
     */
    public record Replacement(int index, int length, String newText) {

        int end() {
            return index + length;
        }
    }

    /** Where the edit with a number was found. */
    private record Match(int number, Replacement replacement) {}

    /**
     * Applies replacements.
     *
     * @param content the text they were found in
     * @param replacements replacements in order that do not overlap
     * @return the changed text
     */
    public static String apply(String content, List<Replacement> replacements) {
        var out = new StringBuilder();
        int position = 0;
        for (Replacement replacement : replacements) {
            out.append(content, position, replacement.index()).append(replacement.newText());
            position = replacement.end();
        }
        return out.append(content, position, content.length()).toString();
    }

    /**
     * Converts CRLF and lone CR line endings to LF.
     *
     * @param text the text
     * @return the text with LF line endings
     */
    public static String normalizeToLf(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    /**
     * Finds the replacements for a call's edits.
     *
     * @param content the file's text, with LF line endings
     * @param edits the edits, at least one
     * @param path the path to name in messages
     * @return the replacements in {@code content}, in order
     * @throws EditException if a text is empty, missing or not unique, edits overlap, or nothing would change
     */
    public static List<Replacement> find(String content, List<Edit> edits, String path) {
        List<Edit> normalized = edits.stream()
                .map(edit -> new Edit(normalizeToLf(edit.oldText()), normalizeToLf(edit.newText())))
                .toList();
        boolean several = edits.size() > 1;
        for (int i = 0; i < normalized.size(); i++) {
            if (normalized.get(i).oldText().isEmpty()) {
                throw new EditException(several ? "edits[" + i + "].oldText must not be empty in " + path + "." + NONE
                        : "oldText must not be empty in " + path + ".");
            }
        }
        boolean fuzzy = normalized.stream().anyMatch(edit -> !content.contains(edit.oldText()));
        String base = fuzzy ? normalizeForFuzzyMatch(content) : content;
        String fuzzyBase = fuzzy ? base : normalizeForFuzzyMatch(content);
        var matches = new ArrayList<Match>();
        for (int i = 0; i < normalized.size(); i++) {
            matches.add(new Match(i, match(base, fuzzyBase, normalized.get(i), several ? i : -1, path)));
        }
        matches.sort(Comparator.comparingInt(match -> match.replacement().index()));
        checkOverlaps(matches, path);
        List<Replacement> found = matches.stream().map(Match::replacement).toList();
        List<Replacement> result = fuzzy ? widenToLines(content, base, found) : found;
        if (apply(content, result).equals(content)) {
            throw new EditException("No changes made to " + path + (several
                    ? ". The replacements produced identical content."
                    : ". The replacement produced identical content. This might indicate an issue with special"
                            + " characters or the text not existing as expected."));
        }
        return result;
    }

    /** Finds one edit; {@code number} is its index, or -1 if it is the only one. */
    private static Replacement match(String base, String fuzzyBase, Edit edit, int number, String path) {
        String old = edit.oldText();
        String fuzzyOld = normalizeForFuzzyMatch(old);
        // Text of only spaces is empty once normalized, which would match everywhere: it only matches exactly.
        boolean blank = fuzzyOld.isEmpty();
        int exact = base.indexOf(old);
        int index = exact >= 0 || blank ? exact : base.indexOf(fuzzyOld);
        if (index < 0) {
            throw new EditException(number < 0
                    ? "Could not find the exact text in " + path
                            + ". The old text must match exactly including all whitespace and newlines."
                    : "Could not find edits[" + number + "] in " + path
                            + ". The oldText must match exactly including all whitespace and newlines." + NONE);
        }
        int occurrences = blank ? countOccurrences(base, old) : countOccurrences(fuzzyBase, fuzzyOld);
        if (occurrences > 1) {
            throw new EditException("Found " + occurrences + " occurrences of " + (number < 0
                    ? "the text in " + path + ". The text must be unique."
                    : "edits[" + number + "] in " + path + ". Each oldText must be unique.")
                    + " Please provide more context to make it unique." + (number < 0 ? "" : NONE));
        }
        return new Replacement(index, exact >= 0 ? old.length() : fuzzyOld.length(), edit.newText());
    }

    private static void checkOverlaps(List<Match> sorted, String path) {
        for (int i = 1; i < sorted.size(); i++) {
            Match previous = sorted.get(i - 1);
            Match current = sorted.get(i);
            if (previous.replacement().end() > current.replacement().index()) {
                throw new EditException("edits[" + previous.number() + "] and edits[" + current.number()
                        + "] overlap in " + path + ". Merge them into one edit or target disjoint regions." + NONE);
            }
        }
    }

    /**
     * Normalizes text for fuzzy matching, as Pi's {@code normalizeForFuzzyMatch}.
     *
     * @param text the text
     * @return the normalized text
     */
    public static String normalizeForFuzzyMatch(String text) {
        String[] lines = Normalizer.normalize(text, Normalizer.Form.NFKC).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            lines[i] = lines[i].stripTrailing();
        }
        String joined = String.join("\n", lines);
        joined = SINGLE_QUOTES.matcher(joined).replaceAll("'");
        joined = DOUBLE_QUOTES.matcher(joined).replaceAll("\"");
        joined = DASHES.matcher(joined).replaceAll("-");
        return SPACES.matcher(joined).replaceAll(" ");
    }

    private static int countOccurrences(String content, String text) {
        int count = 0;
        for (int at = content.indexOf(text); at >= 0; at = content.indexOf(text, at + text.length())) {
            count++;
        }
        return count;
    }

    /**
     * Turns replacements found in fuzzy-normalized text into ones over whole lines of the real text. Replacements
     * that touch the same line become one.
     *
     * @param original the real text
     * @param base the normalized text the replacements were found in
     * @param replacements the replacements in {@code base}, in order
     * @return the replacements in {@code original}, in order
     */
    static List<Replacement> widenToLines(String original, String base, List<Replacement> replacements) {
        List<int[]> originalLines = lineSpans(original);
        List<int[]> baseLines = lineSpans(base);
        if (originalLines.size() != baseLines.size()) {
            throw new EditException(
                    "Cannot preserve unchanged lines because the base content has a different line count.");
        }
        var result = new ArrayList<Replacement>();
        int next = 0;
        while (next < replacements.size()) {
            int startLine = lineEndingAfter(baseLines, 0, replacements.get(next).index() + 1);
            int endLine = lineEndingAfter(baseLines, startLine, replacements.get(next).end());
            int groupStart = baseLines.get(startLine)[0];
            var group = new ArrayList<Replacement>();
            while (next < replacements.size() && replacements.get(next).index() < baseLines.get(endLine)[1]) {
                Replacement replacement = replacements.get(next++);
                endLine = lineEndingAfter(baseLines, endLine, replacement.end());
                group.add(new Replacement(replacement.index() - groupStart, replacement.length(),
                        replacement.newText()));
            }
            String newText = apply(base.substring(groupStart, baseLines.get(endLine)[1]), group);
            int originalStart = originalLines.get(startLine)[0];
            result.add(new Replacement(originalStart, originalLines.get(endLine)[1] - originalStart, newText));
        }
        return result;
    }

    /** The first line, from {@code from} on, that ends at {@code offset} or later. */
    private static int lineEndingAfter(List<int[]> lines, int from, int offset) {
        for (int line = from; line < lines.size(); line++) {
            if (lines.get(line)[1] >= offset) {
                return line;
            }
        }
        throw new EditException("Replacement range is outside the base content.");
    }

    /** Start and end offsets of each line, its line feed included. */
    private static List<int[]> lineSpans(String content) {
        var spans = new ArrayList<int[]>();
        int start = 0;
        while (start < content.length()) {
            int feed = content.indexOf('\n', start);
            int end = feed < 0 ? content.length() : feed + 1;
            spans.add(new int[] {start, end});
            start = end;
        }
        return spans;
    }

    /**
     * Applies replacements found in the LF form of a text to the text itself, so untouched lines keep their
     * line endings and each new text takes the line ending found at its replacement, as Pi's
     * {@code applyReplacementsToOriginal}.
     *
     * @param original the text with its own line endings
     * @param replacements replacements in {@code normalizeToLf(original)}, in order
     * @return the changed text
     */
    public static String applyToOriginal(String original, List<Replacement> replacements) {
        var out = new StringBuilder();
        var offsets = new OriginalOffsets(original);
        int position = 0;
        for (Replacement replacement : replacements) {
            int start = offsets.of(replacement.index());
            String ending = lineEndingAt(original, start);
            appendPart(out, original.substring(position, start));
            appendPart(out, ending.equals("\n") ? replacement.newText()
                    : replacement.newText().replace("\n", ending));
            position = offsets.of(replacement.end());
        }
        appendPart(out, original.substring(position));
        return out.toString();
    }

    /** A CR before a seam and an LF after it would merge into one line break: the CR gets its own LF. */
    private static void appendPart(StringBuilder out, String part) {
        if (part.startsWith("\n") && !out.isEmpty() && out.charAt(out.length() - 1) == '\r') {
            out.append('\n');
        }
        out.append(part);
    }

    /** Maps offsets in the LF text, asked for in order, to the original: only CRLF changes length. */
    private static final class OriginalOffsets {
        private final String original;
        private int crlfBefore;
        private int nextCrlf;

        OriginalOffsets(String original) {
            this.original = original;
            this.nextCrlf = original.indexOf("\r\n");
        }

        int of(int offset) {
            while (nextCrlf >= 0 && nextCrlf - crlfBefore < offset) {
                crlfBefore++;
                nextCrlf = original.indexOf("\r\n", nextCrlf + 2);
            }
            return offset + crlfBefore;
        }
    }

    private static String lineEndingAt(String content, int offset) {
        int feed = content.indexOf('\n', offset);
        if (feed < 0) {
            feed = content.lastIndexOf('\n', offset);
        }
        if (feed < 0) {
            return content.indexOf('\r') >= 0 ? "\r" : "\n";
        }
        return feed > 0 && content.charAt(feed - 1) == '\r' ? "\r\n" : "\n";
    }
}
