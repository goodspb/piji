package com.goodspb.piji.evals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class ExperimentTest {

    private static final Variant CONTROL = Variant.unchanged("control");
    private static final Variant TREATMENT = Variant.unchanged("treatment");

    private static EvalCase evalCase(String id) {
        return new EvalCase(id, Path.of("fixture"), "Do it", (dir, run) -> Grade.pass(""), Duration.ofSeconds(5));
    }

    private static Experiment experiment(List<EvalCase> cases, @Nullable Variant treatment, List<String> models,
            int runs) {
        return new Experiment("test", cases, CONTROL, treatment, models, runs);
    }

    @Test
    void plansEveryCombinationAndAlternatesWhichVariantGoesFirst() {
        var plan = PlannedRun.plan(experiment(List.of(evalCase("a"), evalCase("b")), TREATMENT, List.of("p/m"), 2));

        assertThat(plan).containsExactly(
                new PlannedRun("a", "control", "p/m", 1), new PlannedRun("a", "treatment", "p/m", 1),
                new PlannedRun("a", "treatment", "p/m", 2), new PlannedRun("a", "control", "p/m", 2),
                new PlannedRun("b", "control", "p/m", 1), new PlannedRun("b", "treatment", "p/m", 1),
                new PlannedRun("b", "treatment", "p/m", 2), new PlannedRun("b", "control", "p/m", 2));
        assertThat(PlannedRun.plan(experiment(List.of(evalCase("a")), TREATMENT, List.of("p/m", "p/n"), 3)))
                .hasSize(12).doesNotHaveDuplicates();
    }

    @Test
    void anExperimentWithoutATreatmentRunsOnlyTheControl() {
        assertThat(PlannedRun.plan(experiment(List.of(evalCase("a")), null, List.of("p/m"), 2)))
                .containsExactly(new PlannedRun("a", "control", "p/m", 1), new PlannedRun("a", "control", "p/m", 2));
    }

    @Test
    void rejectsPlansWhoseRunsCouldNotBeToldApart() {
        var one = List.of(evalCase("a"));
        assertThatIllegalArgumentException().isThrownBy(
                () -> experiment(List.of(evalCase("a"), evalCase("a")), null, List.of("p/m"), 1))
                .withMessage("Duplicate case id: a");
        assertThatIllegalArgumentException().isThrownBy(() -> experiment(one, null, List.of("p/m", "p/m"), 1))
                .withMessage("Duplicate model: p/m");
        assertThatIllegalArgumentException().isThrownBy(() -> experiment(one, CONTROL, List.of("p/m"), 1));
        assertThatIllegalArgumentException().isThrownBy(() -> experiment(List.of(), null, List.of("p/m"), 1));
        assertThatIllegalArgumentException().isThrownBy(() -> experiment(one, null, List.of(), 1));
        assertThatIllegalArgumentException().isThrownBy(() -> experiment(one, null, List.of("p/m"), 0));
        for (String model : List.of("m", "/m", "p/")) {
            assertThatIllegalArgumentException().isThrownBy(() -> experiment(one, null, List.of(model), 1));
        }
    }

    @Test
    void rejectsNamesThatCannotBeFileNamesAndImpossibleScores() {
        assertThatIllegalArgumentException().isThrownBy(() -> evalCase("../a"));
        assertThatIllegalArgumentException().isThrownBy(() -> Variant.unchanged("A b"));
        assertThatIllegalArgumentException().isThrownBy(() -> new Grade(1.1, ""));
        assertThatIllegalArgumentException().isThrownBy(() -> new Grade(Double.NaN, ""));
        assertThat(Grade.pass("ok").passed()).isTrue();
        assertThat(new Grade(0.9, "almost").passed()).isFalse();
    }
}
