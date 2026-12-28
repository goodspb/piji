package com.goodspb.piji.evals;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * An experiment as written in code; the models and the number of runs are chosen when it is started.
 *
 * @param name a short name, used on the command line
 * @param description what it finds out, in one line
 * @param cases the tasks
 * @param control the configuration to compare with
 * @param treatment the changed configuration, or {@code null} for an experiment that compares nothing
 */
public record ExperimentDesign(String name, String description, List<EvalCase> cases, Variant control,
        @Nullable Variant treatment) {

    /** Copies the cases. */
    public ExperimentDesign {
        cases = List.copyOf(cases);
    }

    /**
     * Completes the experiment.
     *
     * @param models the models to run with, as {@code provider/id}
     * @param runsPerVariant how often each variant runs each case with each model
     * @return the experiment
     * @throws IllegalArgumentException if the runs could not be told apart, or there are none
     */
    public Experiment with(List<String> models, int runsPerVariant) {
        return new Experiment(name, cases, control, treatment, models, runsPerVariant);
    }
}
