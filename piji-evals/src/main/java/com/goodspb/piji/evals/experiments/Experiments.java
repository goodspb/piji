package com.goodspb.piji.evals.experiments;

import com.goodspb.piji.evals.ExperimentDesign;
import java.nio.file.Path;
import java.util.List;

/** The list of experiments. */
public final class Experiments {

    private Experiments() {}

    /**
     * Every experiment that can be started.
     *
     * @param cases the directory with a project for every case, {@code piji-evals/cases}
     * @return the experiments
     */
    public static List<ExperimentDesign> all(Path cases) {
        return List.of(Smoke.design(cases), EditShape.design(cases));
    }
}
