package com.goodspb.piji.evals;

import java.util.ArrayList;
import java.util.List;

/**
 * The identity of one run.
 *
 * @param caseId the case
 * @param variant the variant's name
 * @param model the model, as {@code provider/id}
 * @param run which repetition, from 1; the control and treatment runs with the same number form a pair
 */
public record PlannedRun(String caseId, String variant, String model, int run) {

    /**
     * Lists every run of an experiment, in the order to run them. The variant that goes first alternates from one
     * repetition to the next, so neither always benefits from the other's prompt cache or suffers from its load.
     *
     * @param experiment the experiment
     * @return the runs
     */
    public static List<PlannedRun> plan(Experiment experiment) {
        var runs = new ArrayList<PlannedRun>();
        for (String model : experiment.models()) {
            for (EvalCase evalCase : experiment.cases()) {
                for (int run = 1; run <= experiment.runsPerVariant(); run++) {
                    List<Variant> order = experiment.variants();
                    for (Variant variant : run % 2 == 1 ? order : order.reversed()) {
                        runs.add(new PlannedRun(evalCase.id(), variant.name(), model, run));
                    }
                }
            }
        }
        return List.copyOf(runs);
    }

    /** The run in one line, for progress output. */
    @Override
    public String toString() {
        return caseId + " | " + variant + " | " + model + " | run " + run;
    }
}
