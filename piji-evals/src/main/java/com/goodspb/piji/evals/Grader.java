package com.goodspb.piji.evals;

import java.nio.file.Path;

/**
 * Judges a finished run. Graders are deterministic: they look at files, run commands and check exit codes, and
 * never ask a model.
 */
@FunctionalInterface
public interface Grader {

    /**
     * Judges a run.
     *
     * @param workdir the project as the agent left it
     * @param run what happened during the run
     * @return the grade
     * @throws Exception if the run cannot be judged; it is then recorded as errored, not as failed
     */
    Grade grade(Path workdir, RunRecord run) throws Exception;
}
