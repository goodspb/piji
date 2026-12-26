package com.goodspb.piji.evals;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Cases to run with a control and, usually, a treatment that differs from it in one thing.
 *
 * @param name a short name
 * @param cases the tasks
 * @param control the configuration to compare with
 * @param treatment the changed configuration, or {@code null} for an experiment that compares nothing
 * @param models the models to run with, as {@code provider/id}
 * @param runsPerVariant how often each variant runs each case with each model
 */
public record Experiment(String name, List<EvalCase> cases, Variant control, @Nullable Variant treatment,
        List<String> models, int runsPerVariant) {

    /** Checks that every planned run will have an identity of its own. */
    public Experiment {
        Names.check("An experiment name", name);
        cases = List.copyOf(cases);
        models = List.copyOf(models);
        Objects.requireNonNull(control, "control");
        requireDistinct("case id", cases.stream().map(EvalCase::id).toList());
        requireDistinct("model", models);
        if (treatment != null && treatment.name().equals(control.name())) {
            throw new IllegalArgumentException("Control and treatment are both named " + control.name());
        }
        for (String model : models) {
            int slash = model.indexOf('/');
            if (slash <= 0 || slash == model.length() - 1) {
                throw new IllegalArgumentException("A model must be provider/id, but is \"" + model + "\"");
            }
        }
        if (runsPerVariant < 1) {
            throw new IllegalArgumentException("Runs per variant must be at least 1, but is " + runsPerVariant);
        }
    }

    /**
     * The variants to run.
     *
     * @return the control, then the treatment if there is one
     */
    public List<Variant> variants() {
        return Stream.of(control, treatment).filter(Objects::nonNull).toList();
    }

    private static void requireDistinct(String what, List<String> values) {
        if (values.isEmpty()) {
            throw new IllegalArgumentException("An experiment needs at least one " + what);
        }
        var seen = new HashSet<String>();
        for (String value : values) {
            if (!seen.add(value)) {
                throw new IllegalArgumentException("Duplicate " + what + ": " + value);
            }
        }
    }
}
