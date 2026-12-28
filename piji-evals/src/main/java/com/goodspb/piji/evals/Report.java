package com.goodspb.piji.evals;

import com.goodspb.piji.ai.Usage;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/**
 * What an experiment showed.
 *
 * <p>The control run and the treatment run of the same case, model and repetition form a pair. Only pairs with exactly
 * one score on both sides are compared. If any pair is incomplete, the pass rate it would belong to is withheld: runs
 * rarely fail at random, so the rate of the remaining ones could mislead. Without a treatment, every control run is a
 * "pair" of its own.
 *
 * @param experiment the experiment's name
 * @param control the control's name
 * @param treatment the treatment's name, or {@code null} if nothing was compared
 * @param overall all cases and models together
 * @param cases every case with every model, in the order of the plan
 * @param blocked the incomplete pairs
 * @param totals what each variant used, control first
 */
public record Report(String experiment, String control, @Nullable String treatment, Comparison overall,
        List<CaseComparison> cases, List<Blocked> blocked, List<Total> totals) {

    /** Copies the lists. */
    public Report {
        cases = List.copyOf(cases);
        blocked = List.copyOf(blocked);
        totals = List.copyOf(totals);
    }

    /** Something to know before trusting a pass rate. */
    public enum Flag {
        /** The treatment passed exactly as often as the control. */
        NO_LIFT,
        /** The treatment passed less often than the control. */
        WORSE,
        /** Both variants always passed or both always failed, so the cases cannot show a difference. */
        SATURATED,
        /** Some variant both passed and failed the same case with the same model. */
        FLAKY,
        /** Every variant ran only once, so nobody knows whether the result is stable. */
        SINGLE_RUN;

        /**
         * The name used in reports.
         *
         * @return for example {@code no-lift}
         */
        public String label() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    /**
     * A number measured on both sides of the same pairs.
     *
     * @param controlSum the sum over the control runs
     * @param treatmentSum the sum over the treatment runs, or {@code null} if nothing was compared
     * @param pairs how many pairs have the number, at least 1
     */
    public record Paired(double controlSum, @Nullable Double treatmentSum, int pairs) {

        /**
         * The control's mean.
         *
         * @return the mean
         */
        public double control() {
            return controlSum / pairs;
        }

        /**
         * The treatment's mean.
         *
         * @return the mean, or {@code null} if nothing was compared
         */
        public @Nullable Double treatment() {
            return treatmentSum == null ? null : (Double) (treatmentSum / pairs);
        }

        /**
         * How much higher the treatment's mean is.
         *
         * @return the difference, or {@code null} if nothing was compared
         */
        public @Nullable Double delta() {
            return treatmentSum == null ? null : (Double) ((treatmentSum - controlSum) / pairs);
        }
    }

    /**
     * The results of a group of pairs.
     *
     * @param planned how many pairs were planned
     * @param eligible how many of them are complete; only these are counted below
     * @param passRate the share of runs that passed, or {@code null} if a pair is incomplete
     * @param tokens tokens per run, or {@code null} without complete pairs
     * @param turns responses per run, or {@code null} without complete pairs
     * @param toolCalls tool calls per run, or {@code null} without complete pairs
     * @param toolErrors tool calls that failed per run, or {@code null} without complete pairs
     * @param costUsd cost per run, or {@code null} without complete pairs of a model with prices
     * @param flags what to know before trusting the pass rate
     */
    public record Comparison(int planned, int eligible, @Nullable Paired passRate, @Nullable Paired tokens,
            @Nullable Paired turns, @Nullable Paired toolCalls, @Nullable Paired toolErrors,
            @Nullable Paired costUsd, List<Flag> flags) {

        /** Copies the flags. */
        public Comparison {
            flags = List.copyOf(flags);
        }
    }

    /**
     * The results of one case with one model.
     *
     * @param caseId the case
     * @param model the model, as {@code provider/id}
     * @param comparison the results
     */
    public record CaseComparison(String caseId, String model, Comparison comparison) {}

    /**
     * A pair that cannot be compared.
     *
     * @param caseId the case
     * @param model the model
     * @param run the repetition
     * @param reasons what is wrong, each starting with the variant's name
     */
    public record Blocked(String caseId, String model, int run, List<String> reasons) {

        /** Copies the reasons. */
        public Blocked {
            reasons = List.copyOf(reasons);
        }
    }

    /**
     * What all runs of a variant used, errored ones included.
     *
     * @param variant the variant's name
     * @param runs how many runs have a result
     * @param errored how many of them errored
     * @param pricedRuns how many used a model with prices; the cost in {@code usage} covers only these
     * @param usage tokens and cost
     * @param turns responses
     * @param toolCalls tool calls
     * @param toolErrors tool calls that failed
     * @param elapsed how long the agent worked
     */
    public record Total(String variant, int runs, int errored, int pricedRuns, Usage usage, int turns, int toolCalls,
            int toolErrors, Duration elapsed) {}

    /**
     * Compares the outcomes of an experiment.
     *
     * @param experiment the experiment
     * @param plan its runs, from {@link PlannedRun#plan}
     * @param observations the outcomes; planned runs without one are reported as blocked
     * @return the report
     * @throws IllegalArgumentException if an outcome belongs to no planned run
     */
    public static Report of(Experiment experiment, List<PlannedRun> plan, List<Observation> observations) {
        return new ReportBuilder(experiment, plan, observations).build();
    }

    /**
     * Whether every planned run has a score.
     *
     * @return {@code false} if the overall pass rate is withheld
     */
    public boolean complete() {
        return blocked.isEmpty();
    }

    /**
     * The content of {@code report.txt}.
     *
     * @return the text, ending with a newline
     */
    public String toText() {
        return new ReportText(this).render();
    }

    /**
     * The content of {@code report.json}. Absent and withheld values are left out.
     *
     * @return the JSON object
     */
    public ObjectNode toJson() {
        return ReportJson.of(this);
    }
}
