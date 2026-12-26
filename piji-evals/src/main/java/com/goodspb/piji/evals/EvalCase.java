package com.goodspb.piji.evals;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * One task: a small project, what to ask the agent, and how to judge the result.
 *
 * @param id a short name, unique in its experiment
 * @param fixture the project directory, copied to a new temporary directory for every run
 * @param task the message sent to the agent
 * @param grader judges the project after the run
 * @param timeout how long the agent may work before the run is stopped and recorded as errored
 */
public record EvalCase(String id, Path fixture, String task, Grader grader, Duration timeout) {

    /** Checks the id and the timeout. */
    public EvalCase {
        Names.check("A case id", id);
        Objects.requireNonNull(fixture, "fixture");
        Objects.requireNonNull(grader, "grader");
        if (task.isBlank()) {
            throw new IllegalArgumentException("Case " + id + " has no task");
        }
        if (!timeout.isPositive()) {
            throw new IllegalArgumentException("Case " + id + " needs a positive timeout");
        }
    }
}
