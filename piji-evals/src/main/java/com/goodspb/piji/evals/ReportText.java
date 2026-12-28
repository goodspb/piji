package com.goodspb.piji.evals;

import java.util.List;
import java.util.Locale;
import java.util.function.DoubleFunction;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/** Writes a {@link Report} for people. */
final class ReportText {

    private static final int MAX_REASON = 200;

    private final Report report;
    private final StringBuilder out = new StringBuilder();

    ReportText(Report report) {
        this.report = report;
    }

    String render() {
        line(report.treatment() == null ? report.experiment() + ": " + report.control()
                : report.experiment() + ": " + report.treatment() + " compared with " + report.control());
        section("Overall", report.overall());
        for (Report.CaseComparison result : report.cases()) {
            section(result.caseId() + " | " + result.model(), result.comparison());
        }
        line("");
        line("Totals, errored runs included");
        report.totals().forEach(this::total);
        if (!report.complete()) {
            line("");
            line(report.treatment() == null ? "Runs without a score" : "Incomplete pairs");
            for (Report.Blocked blocked : report.blocked()) {
                line("  " + blocked.caseId() + " | " + blocked.model() + " | run " + blocked.run() + ": "
                        + blocked.reasons().stream().map(ReportText::shorten).collect(Collectors.joining("; ")));
            }
        }
        return out.toString();
    }

    private void section(String title, Report.Comparison result) {
        boolean compared = report.treatment() != null;
        line("");
        line(title);
        row(compared ? "Pairs" : "Runs",
                result.eligible() + " of " + result.planned() + (compared ? " complete" : " scored"));
        row("Pass rate", result.passRate() == null
                ? "withheld, because some " + (compared ? "pairs are incomplete" : "runs have no score")
                : paired(result.passRate(), result, rate -> format("%.1f%%", rate * 100),
                        delta -> format("%+.1f pp", delta * 100)));
        count("Tokens", result.tokens(), result);
        count("Turns", result.turns(), result);
        count("Tools", result.toolCalls(), result);
        count("Tool errs", result.toolErrors(), result);
        row("Cost", paired(result.costUsd(), result, value -> format("$%.4f", value),
                delta -> (delta < 0 ? "-" : "+") + format("$%.4f", Math.abs(delta))));
        List<Report.Flag> flags = result.flags();
        if (!flags.isEmpty()) {
            row("Flags", flags.stream().map(Report.Flag::label).collect(Collectors.joining(", ")));
        }
    }

    private void count(String label, Report.@Nullable Paired mean, Report.Comparison result) {
        row(label, paired(mean, result, value -> format("%.1f", value), delta -> format("%+.1f", delta)));
    }

    /** The difference and both means, or the only mean; and how many pairs have the number, if not all. */
    private String paired(Report.@Nullable Paired paired, Report.Comparison result, DoubleFunction<String> value,
            DoubleFunction<String> difference) {
        if (paired == null) {
            return "unavailable";
        }
        Double treatment = paired.treatment();
        Double delta = paired.delta();
        boolean partial = paired.pairs() < result.eligible();
        String control = value.apply(paired.control());
        if (treatment == null || delta == null) {
            return control + (partial ? " (" + paired.pairs() + " of " + result.eligible() + " runs)" : "");
        }
        return difference.apply(delta) + " (" + report.treatment() + " " + value.apply(treatment) + ", "
                + report.control() + " " + control
                + (partial ? "; " + paired.pairs() + " of " + result.eligible() + " pairs" : "") + ")";
    }

    private void total(Report.Total total) {
        String cost = total.pricedRuns() == 0 ? "cost unavailable"
                : format("$%.4f", total.usage().cost().total()) + (total.pricedRuns() == total.runs() ? ""
                        : " (" + total.pricedRuns() + " of " + total.runs() + " runs priced)");
        line("  " + total.variant() + ": " + total.runs() + " runs, " + total.errored() + " errored, "
                + total.usage().totalTokens() + " tokens, " + cost + ", " + total.turns() + " turns, "
                + total.toolCalls() + " tool calls (" + total.toolErrors() + " failed),"
                + " " + format("%.1f s", total.elapsed().toMillis() / 1000.0));
    }

    /** Provider errors can be whole web pages; {@code report.json} has the full text. */
    static String shorten(String reason) {
        String oneLine = reason.strip().replaceAll("\\s+", " ");
        return oneLine.length() <= MAX_REASON ? oneLine : oneLine.substring(0, MAX_REASON) + "...";
    }

    private void row(String label, String value) {
        line(format("  %-9s  %s", label, value));
    }

    private void line(String text) {
        out.append(text).append('\n');
    }

    private static String format(String pattern, Object... arguments) {
        return String.format(Locale.ROOT, pattern, arguments);
    }
}
