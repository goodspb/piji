package com.goodspb.piji.evals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UsageCost;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class ReportTest {

    private static final String MODEL = "p/m";

    private static Experiment experiment(List<String> cases, boolean compare, List<String> models, int runs) {
        return new Experiment("test", cases.stream().map(id -> new EvalCase(id, Path.of("fixture"), "Do it",
                (dir, run) -> Grade.pass(""), Duration.ofSeconds(5))).toList(), Variant.unchanged("old"),
                compare ? Variant.unchanged("new") : null, models, runs);
    }

    private static RunRecord record(long tokens, @Nullable Double cost, int turns) {
        var usage = new Usage(tokens, 0, 0, 0, tokens, new UsageCost(cost == null ? 0 : cost, 0, 0, 0,
                cost == null ? 0 : cost));
        return new RunRecord(StopReason.STOP, null, "", turns, 1, 0, usage, cost != null, Duration.ofSeconds(2));
    }

    private static Observation scored(PlannedRun run, double score) {
        return scored(run, score, record(100, 0.01, 2));
    }

    private static Observation scored(PlannedRun run, double score, RunRecord record) {
        return new Observation(run, new Grade(score, ""), null, record);
    }

    private static Observation errored(PlannedRun run, String error) {
        return new Observation(run, null, error, record(50, 0.01, 1));
    }

    private static Report report(Experiment experiment, Function<PlannedRun, Observation> outcome) {
        var plan = PlannedRun.plan(experiment);
        return Report.of(experiment, plan, plan.stream().map(outcome).toList());
    }

    private static boolean isNew(PlannedRun run) {
        return run.variant().equals("new");
    }

    private static Report.Paired passRate(Report.Comparison comparison) {
        var rate = comparison.passRate();
        assertThat(rate).isNotNull();
        return rate;
    }

    @Test
    void comparesPassRatesAndMeansPerCaseAndOverall() {
        // Case a: old passes 1 of 2, new 2 of 2. Case b: both always pass.
        var report = report(experiment(List.of("a", "b"), true, List.of(MODEL), 2), run -> scored(run,
                run.caseId().equals("a") && !isNew(run) && run.run() == 1 ? 0.5 : 1,
                isNew(run) ? record(300, 0.03, 4) : record(100, 0.01, 2)));

        assertThat(report.complete()).isTrue();
        assertThat(report.blocked()).isEmpty();
        var overall = report.overall();
        assertThat(overall.planned()).isEqualTo(4);
        assertThat(overall.eligible()).isEqualTo(4);
        assertThat(passRate(overall)).isEqualTo(new Report.Paired(3, 4.0, 4));
        assertThat(passRate(overall).control()).isEqualTo(0.75);
        assertThat(passRate(overall).delta()).isEqualTo(0.25);
        assertThat(overall.tokens()).isNotNull().extracting(Report.Paired::delta).isEqualTo(200.0);
        assertThat(overall.turns()).isNotNull().extracting(Report.Paired::treatment).isEqualTo(4.0);
        assertThat(overall.costUsd()).isNotNull()
                .satisfies(cost -> assertThat(cost.delta()).isCloseTo(0.02, within(1e-9)));
        assertThat(overall.flags()).containsExactly(Report.Flag.FLAKY);

        assertThat(report.cases()).extracting(Report.CaseComparison::caseId).containsExactly("a", "b");
        assertThat(passRate(report.cases().get(0).comparison()).delta()).isEqualTo(0.5);
        assertThat(report.cases().get(1).comparison().flags())
                .containsExactly(Report.Flag.NO_LIFT, Report.Flag.SATURATED);
    }

    @Test
    void anErroredRunWithholdsTheOverallPassRateButNotThatOfOtherCases() {
        var report = report(experiment(List.of("a", "b"), true, List.of(MODEL), 2),
                run -> run.caseId().equals("a") && run.run() == 2 && isNew(run)
                        ? errored(run, "Timed out") : scored(run, 1, record(isNew(run) ? 150 : 100, null, 2)));

        assertThat(report.complete()).isFalse();
        assertThat(report.blocked())
                .containsExactly(new Report.Blocked("a", MODEL, 2, List.of("new: Timed out")));
        assertThat(report.overall().passRate()).isNull();
        assertThat(report.overall().eligible()).isEqualTo(3);
        assertThat(report.overall().flags()).isEmpty();
        // Only complete pairs count, so the control run whose partner errored does not shift the means.
        assertThat(report.overall().tokens()).isEqualTo(new Report.Paired(300, 450.0, 3));
        assertThat(report.cases().get(0).comparison().passRate()).isNull();
        assertThat(report.cases().get(1).comparison().passRate()).isNotNull();
    }

    @Test
    void missingAndRepeatedResultsBlockTheirPair() {
        var experiment = experiment(List.of("a"), true, List.of(MODEL), 2);
        var old1 = new PlannedRun("a", "old", MODEL, 1);
        var new1 = new PlannedRun("a", "new", MODEL, 1);
        var old2 = new PlannedRun("a", "old", MODEL, 2);

        var report = Report.of(experiment, PlannedRun.plan(experiment),
                List.of(scored(old1, 1), scored(old1, 0), scored(new1, 1), scored(old2, 1)));

        assertThat(report.blocked()).containsExactly(
                new Report.Blocked("a", MODEL, 1, List.of("old: 2 results")),
                new Report.Blocked("a", MODEL, 2, List.of("new: no result")));
        assertThat(report.overall().eligible()).isZero();
        assertThat(report.overall().tokens()).isNull();
        assertThat(report.toText()).contains("Tokens     unavailable");
    }

    @Test
    void rejectsAResultThatWasNotPlanned() {
        var experiment = experiment(List.of("a"), false, List.of(MODEL), 1);
        var stray = scored(new PlannedRun("a", "old", MODEL, 9), 1);
        assertThatIllegalArgumentException().isThrownBy(
                () -> Report.of(experiment, PlannedRun.plan(experiment), List.of(stray)))
                .withMessage("Not in the plan: a | old | p/m | run 9");
    }

    @Test
    void flagsWorseSaturatedAndSingleRuns() {
        var one = experiment(List.of("a"), true, List.of(MODEL), 1);
        assertThat(report(one, run -> scored(run, isNew(run) ? 0 : 1)).overall().flags())
                .containsExactly(Report.Flag.WORSE, Report.Flag.SINGLE_RUN);
        assertThat(report(one, run -> scored(run, 0)).overall().flags())
                .containsExactly(Report.Flag.NO_LIFT, Report.Flag.SATURATED, Report.Flag.SINGLE_RUN);
        // Equal at 50% is no lift, but there was room for one.
        var two = experiment(List.of("a"), true, List.of(MODEL), 2);
        assertThat(report(two, run -> scored(run, run.run() - 1)).overall().flags())
                .containsExactly(Report.Flag.NO_LIFT, Report.Flag.FLAKY);
    }

    @Test
    void differentResultsOfDifferentModelsOrCasesAreNotFlaky() {
        var report = report(experiment(List.of("a", "b"), true, List.of(MODEL, "p/n"), 2),
                run -> scored(run, run.model().equals(MODEL) && run.caseId().equals("a") ? 1 : 0));

        assertThat(report.overall().flags()).containsExactly(Report.Flag.NO_LIFT);
        assertThat(report.cases()).hasSize(4).extracting(Report.CaseComparison::model)
                .containsExactly(MODEL, MODEL, "p/n", "p/n");
    }

    @Test
    void costCoversOnlyModelsWithPrices() {
        var report = report(experiment(List.of("a"), true, List.of(MODEL, "local/free"), 1),
                run -> scored(run, 1, record(100, run.model().equals(MODEL) ? 0.02 : null, 1)));

        assertThat(report.overall().costUsd()).isEqualTo(new Report.Paired(0.02, 0.02, 1));
        assertThat(report.cases().get(1).comparison().costUsd()).isNull();
        assertThat(report.totals().getFirst().pricedRuns()).isEqualTo(1);
        assertThat(report.toText())
                .contains("Cost       +$0.0000 (new $0.0200, old $0.0200; 1 of 2 pairs)")
                .contains("$0.0200 (1 of 2 runs priced)");
    }

    @Test
    void totalsIncludeErroredRuns() {
        var report = report(experiment(List.of("a"), true, List.of(MODEL), 2),
                run -> isNew(run) && run.run() == 1 ? errored(run, "boom") : scored(run, 1));

        var total = report.totals().get(1);
        assertThat(total.variant()).isEqualTo("new");
        assertThat(total.runs()).isEqualTo(2);
        assertThat(total.errored()).isEqualTo(1);
        assertThat(total.usage().totalTokens()).isEqualTo(150);
        assertThat(total.turns()).isEqualTo(3);
        assertThat(total.toolCalls()).isEqualTo(2);
        assertThat(total.elapsed()).isEqualTo(Duration.ofSeconds(4));
    }

    @Test
    void anExperimentWithoutATreatmentReportsOnlyItsPassRate() {
        var experiment = experiment(List.of("a"), false, List.of(MODEL), 2);
        var report = report(experiment, run -> scored(run, 1));

        assertThat(passRate(report.overall())).isEqualTo(new Report.Paired(2, null, 2));
        assertThat(passRate(report.overall()).delta()).isNull();
        assertThat(report.overall().flags()).isEmpty();
        assertThat(report.totals()).hasSize(1);
        assertThat(report.toText()).contains("Runs       2 of 2 scored", "Pass rate  100.0%", "Tokens     100.0")
                .doesNotContain("pp");

        var failed = report(experiment, run -> run.run() == 1 ? errored(run, "boom") : scored(run, 1));
        assertThat(failed.complete()).isFalse();
        assertThat(failed.toText()).contains("Pass rate  withheld", "a | p/m | run 1: old: boom");
    }

    @Test
    void writesTheTextForPeople() {
        var report = report(experiment(List.of("a"), true, List.of(MODEL), 1),
                run -> isNew(run) ? errored(run, "400:\n  bad\trequest " + "x".repeat(500)) : scored(run, 1));

        assertThat(report.toText()).startsWith("""
                test: new compared with old

                Overall
                  Pairs      0 of 1 complete
                  Pass rate  withheld, because some pairs are incomplete
                """).endsWith("\n");
        assertThat(report.toText().lines()).allSatisfy(line -> assertThat(line).hasSizeLessThan(300))
                .anyMatch(line -> line.startsWith("  a | p/m | run 1: new: 400: bad request xxx"));
    }

    @Test
    void writesBothFilesAndLeavesOutWhatIsWithheld(@TempDir Path dir) throws Exception {
        var experiment = experiment(List.of("a", "b"), true, List.of(MODEL), 1);
        var report = report(experiment,
                run -> run.caseId().equals("b") && isNew(run) ? errored(run, "boom") : scored(run, 1));
        var results = ResultsDirectory.create(dir, experiment, PlannedRun.plan(experiment),
                new ResultsDirectory.Build("1", null), Instant.EPOCH);

        results.write(report);

        assertThat(results.path().resolve("report.txt")).hasContent(report.toText());
        var json = JsonMapper.builder().build().readTree(Files.readString(results.path().resolve("report.json")));
        assertThat(json.path("complete").asBoolean(true)).isFalse();
        assertThat(json.path("overall").has("passRate")).isFalse();
        assertThat(json.path("overall").path("tokens").path("pairs").asInt()).isEqualTo(1);
        var first = json.path("cases").get(0);
        assertThat(first.path("case").asString()).isEqualTo("a");
        assertThat(first.path("passRate").path("delta").asDouble(-1)).isZero();
        assertThat(Stream.of(0, 1, 2).map(i -> first.path("flags").get(i).asString()))
                .containsExactly("no-lift", "saturated", "single-run");
        assertThat(json.path("blocked").get(0).path("reasons").get(0).asString()).isEqualTo("new: boom");
        assertThat(json.path("totals").get(1).path("errored").asInt()).isEqualTo(1);
    }
}
