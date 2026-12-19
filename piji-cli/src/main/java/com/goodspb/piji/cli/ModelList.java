package com.goodspb.piji.cli;

import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** Prints {@code --list-models}, a port of Pi's {@code listModels} and its fuzzy search. */
final class ModelList {

    private static final Pattern LETTERS_DIGITS = Pattern.compile("([a-z]+)([0-9]+)");
    private static final Pattern DIGITS_LETTERS = Pattern.compile("([0-9]+)([a-z]+)");
    private static final String WORD_BOUNDARY = " -_./:";

    private ModelList() {}

    /**
     * Prints the models as a table: sorted by provider and id, or best matches first when searching.
     *
     * @param models the models whose provider has credentials
     * @param search the fuzzy search; empty for all
     * @param out where to print
     */
    static void print(List<Model> models, String search, PrintStream out) {
        if (models.isEmpty()) {
            out.println(ModelSelection.NO_MODELS);
            return;
        }
        var sorted = new ArrayList<>(models);
        sorted.sort(Comparator.comparing(Model::provider).thenComparing(Model::id));
        List<Model> shown = filter(sorted, search);
        if (shown.isEmpty()) {
            out.println("No models matching \"" + search + "\"");
            return;
        }
        var rows = new ArrayList<List<String>>();
        rows.add(List.of("provider", "model", "context", "max-out", "thinking", "images"));
        for (Model model : shown) {
            rows.add(List.of(model.provider(), model.id(), tokens(model.contextWindow()), tokens(model.maxTokens()),
                    model.reasoning() ? "yes" : "no", model.input().contains(InputType.IMAGE) ? "yes" : "no"));
        }
        int[] widths = new int[rows.getFirst().size()];
        for (List<String> row : rows) {
            for (int i = 0; i < row.size(); i++) {
                widths[i] = Math.max(widths[i], row.get(i).length());
            }
        }
        for (List<String> row : rows) {
            var line = new StringBuilder();
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) {
                    line.append("  ");
                }
                line.append(row.get(i)).append(" ".repeat(widths[i] - row.get(i).length()));
            }
            out.println(line);
        }
    }

    /** Pi's {@code fuzzyFilter}: every whitespace- or slash-separated token must match; lower scores first. */
    static List<Model> filter(List<Model> models, String search) {
        List<String> tokens = List.of(search.strip().split("[\\s/]+")).stream().filter(t -> !t.isEmpty()).toList();
        if (tokens.isEmpty()) {
            return models;
        }
        record Scored(Model model, double score) {}
        var scored = new ArrayList<Scored>();
        for (Model model : models) {
            String text = model.provider() + " " + model.id();
            double total = 0;
            boolean all = true;
            for (String token : tokens) {
                Double score = match(token, text);
                if (score == null) {
                    all = false;
                    break;
                }
                total += score;
            }
            if (all) {
                scored.add(new Scored(model, total));
            }
        }
        // A stable sort keeps the provider order among equal scores.
        scored.sort(Comparator.comparingDouble(Scored::score));
        return scored.stream().map(Scored::model).toList();
    }

    /** Pi's {@code fuzzyMatch}: the score, lower is better, or {@code null} if the query does not match. */
    static @Nullable Double match(String query, String text) {
        String q = query.toLowerCase(Locale.ROOT);
        String t = text.toLowerCase(Locale.ROOT);
        Double primary = matchQuery(q, t);
        if (primary != null) {
            return primary;
        }
        Matcher lettersDigits = LETTERS_DIGITS.matcher(q);
        Matcher digitsLetters = DIGITS_LETTERS.matcher(q);
        String swapped = lettersDigits.matches() ? lettersDigits.group(2) + lettersDigits.group(1)
                : digitsLetters.matches() ? digitsLetters.group(2) + digitsLetters.group(1) : "";
        if (swapped.isEmpty()) {
            return null;
        }
        Double swappedScore = matchQuery(swapped, t);
        return swappedScore == null ? null : swappedScore + 5;
    }

    private static @Nullable Double matchQuery(String query, String text) {
        if (query.isEmpty()) {
            return 0.0;
        }
        if (query.length() > text.length()) {
            return null;
        }
        // Greedy alignment: each query character at its first occurrence after the previous one.
        int[] positions = new int[query.length()];
        int last = -1;
        for (int i = 0; i < query.length(); i++) {
            int found = text.indexOf(query.charAt(i), last + 1);
            if (found < 0) {
                return null;
            }
            positions[i] = found;
            last = found;
        }
        double score = score(text, positions);
        // The greedy alignment can scatter the query over an unrelated part; also try every contiguous match.
        for (int start = text.indexOf(query); start >= 0; start = text.indexOf(query, start + 1)) {
            for (int k = 0; k < positions.length; k++) {
                positions[k] = start + k;
            }
            score = Math.min(score, score(text, positions));
        }
        return query.equals(text) ? score - 100 : score;
    }

    private static double score(String text, int[] positions) {
        double score = 0;
        int last = -1;
        int consecutive = 0;
        for (int i : positions) {
            if (last == i - 1) {
                consecutive++;
                score -= consecutive * 5;
            } else {
                consecutive = 0;
                if (last >= 0) {
                    score += (i - last - 1) * 2;
                }
            }
            if (i == 0 || WORD_BOUNDARY.indexOf(text.charAt(i - 1)) >= 0) {
                score -= 10;
            }
            score += i * 0.1;
            last = i;
        }
        return score;
    }

    /** Pi's {@code formatTokenCount}: 200000 is {@code 200K}, 1000000 is {@code 1M}, 1500 is {@code 1.5K}. */
    static String tokens(int count) {
        if (count >= 1_000_000) {
            return compact(count / 1_000_000.0) + "M";
        }
        if (count >= 1_000) {
            return compact(count / 1_000.0) + "K";
        }
        return Integer.toString(count);
    }

    private static String compact(double value) {
        return value % 1 == 0 ? Long.toString((long) value) : String.format(Locale.ROOT, "%.1f", value);
    }
}
