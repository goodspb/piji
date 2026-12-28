package com.goodspb.piji.coding.internal;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Finds and applies one exact text replacement, a port of Pi's {@code edit-diff.ts} for a single edit.
 *
 * <p>Matching works on text with LF line endings. An exact match is tried first; failing that, a fuzzy match
 * ignores trailing whitespace, Unicode compatibility forms, smart quotes, dashes and special spaces. A fuzzy
 * match replaces whole lines, so the lines it touches take their normalized form.
 */
public final class TextEdit {

    private static final Pattern SINGLE_QUOTES = Pattern.compile("[\u2018\u2019\u201A\u201B]");
    private static final Pattern DOUBLE_QUOTES = Pattern.compile("[\u201C\u201D\u201E\u201F]");
    private static final Pattern DASHES = Pattern.compile("[\u2010\u2011\u2012\u2013\u2014\u2015\u2212]");
    private static final Pattern SPACES = Pattern.compile("[\u00A0\u2002-\u200A\u202F\u205F\u3000]");

    private TextEdit() {}

    /** A failed edit; the message is meant for the model. */
    public static final class EditException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        EditException(String message) {
            super(message);
        }
    }

    /**
     * A replacement in LF text.
     *
     * @param index where the replaced range starts
     * @param length the replaced range's length
     * @param newText the text put in its place
     */
    public record Replacement(int index, int length, String newText) {

        /**
         * Applies the replacement.
         *
         * @param content the text it was found in
         * @return the changed text
         */
        public String applyTo(String content) {
            return content.substring(0, index) + newText + content.substring(index + length);
        }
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
     * Finds the replacement for one edit, with Pi's error messages.
     *
     * @param content the file's text, with LF line endings
     * @param oldText the text to replace
     * @param newText the replacement
     * @param path the path to name in messages
     * @return the replacement in {@code content}
     * @throws EditException if the text is empty, missing, not unique, or the edit changes nothing
     */
    public static Replacement find(String content, String oldText, String newText, String path) {
        String old = normalizeToLf(oldText);
        String replacement = normalizeToLf(newText);
        if (old.isEmpty()) {
            throw new EditException("oldText must not be empty in " + path + ".");
        }
        int exact = content.indexOf(old);
        String base = exact >= 0 ? content : normalizeForFuzzyMatch(content);
        String target = exact >= 0 ? old : normalizeForFuzzyMatch(old);
        int index = exact >= 0 ? exact : base.indexOf(target);
        // Text of only spaces is empty once normalized, which would match everywhere: it only matches exactly.
        boolean blank = normalizeForFuzzyMatch(old).isEmpty();
        if (index < 0 || exact < 0 && blank) {
            throw new EditException("Could not find the exact text in " + path
                    + ". The old text must match exactly including all whitespace and newlines.");
        }
        int occurrences = blank ? countOccurrences(base, old)
                : countOccurrences(normalizeForFuzzyMatch(base), normalizeForFuzzyMatch(old));
        if (occurrences > 1) {
            throw new EditException("Found " + occurrences + " occurrences of the text in " + path
                    + ". The text must be unique. Please provide more context to make it unique.");
        }
        var found = new Replacement(index, target.length(), replacement);
        Replacement result = exact >= 0 ? found : widenToLines(content, base, found);
        if (result.applyTo(content).equals(content)) {
            throw new EditException("No changes made to " + path + ". The replacement produced identical content."
                    + " This might indicate an issue with special characters or the text not existing as expected.");
        }
        return result;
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
     * Turns a replacement found in fuzzy-normalized text into one over whole lines of the real text.
     *
     * @param original the real text
     * @param base the normalized text the replacement was found in
     * @param replacement the replacement in {@code base}
     * @return the replacement in {@code original}
     */
    static Replacement widenToLines(String original, String base, Replacement replacement) {
        List<int[]> originalLines = lineSpans(original);
        List<int[]> baseLines = lineSpans(base);
        if (originalLines.size() != baseLines.size()) {
            throw new EditException(
                    "Cannot preserve unchanged lines because the base content has a different line count.");
        }
        int end = replacement.index() + replacement.length();
        int startLine = 0;
        while (startLine < baseLines.size() && baseLines.get(startLine)[1] <= replacement.index()) {
            startLine++;
        }
        int endLine = startLine;
        while (endLine < baseLines.size() && baseLines.get(endLine)[1] < end) {
            endLine++;
        }
        if (endLine >= baseLines.size()) {
            throw new EditException("Replacement range is outside the base content.");
        }
        int groupStart = baseLines.get(startLine)[0];
        String group = base.substring(groupStart, baseLines.get(endLine)[1]);
        String newText = new Replacement(replacement.index() - groupStart, replacement.length(),
                replacement.newText()).applyTo(group);
        int originalStart = originalLines.get(startLine)[0];
        return new Replacement(originalStart, originalLines.get(endLine)[1] - originalStart, newText);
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
     * Applies a replacement found in the LF form of a text to the text itself, so untouched lines keep their
     * line endings and the new text takes the line ending found at the replacement, as Pi's
     * {@code applyReplacementsToOriginal}.
     *
     * @param original the text with its own line endings
     * @param replacement a replacement in {@code normalizeToLf(original)}
     * @return the changed text
     */
    public static String applyToOriginal(String original, Replacement replacement) {
        int start = toOriginal(original, replacement.index());
        int end = toOriginal(original, replacement.index() + replacement.length());
        String ending = lineEndingAt(original, start);
        String newText = ending.equals("\n") ? replacement.newText() : replacement.newText().replace("\n", ending);
        var out = new StringBuilder();
        for (String part : List.of(original.substring(0, start), newText, original.substring(end))) {
            // A CR before a seam and an LF after it would merge into one line break: give the CR its own LF.
            if (!part.isEmpty() && !out.isEmpty() && out.charAt(out.length() - 1) == '\r' && part.charAt(0) == '\n') {
                out.append('\n');
            }
            out.append(part);
        }
        return out.toString();
    }

    /** Maps an offset in the LF text to the original: only CRLF changes length when normalizing. */
    private static int toOriginal(String original, int offset) {
        int crlfBefore = 0;
        for (int at = original.indexOf("\r\n"); at >= 0 && at - crlfBefore < offset; at = original.indexOf("\r\n", at + 2)) {
            crlfBefore++;
        }
        return offset + crlfBefore;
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
