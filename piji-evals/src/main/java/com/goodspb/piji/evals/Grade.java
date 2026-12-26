package com.goodspb.piji.evals;

import java.util.Objects;

/**
 * A grader's verdict.
 *
 * @param score from 0 to 1; only 1 counts as a pass
 * @param note why, for whoever reads the results
 */
public record Grade(double score, String note) {

    /** Checks the score. */
    public Grade {
        if (!(score >= 0 && score <= 1)) {
            throw new IllegalArgumentException("A score must be between 0 and 1, but is " + score);
        }
        Objects.requireNonNull(note, "note");
    }

    /**
     * A full score.
     *
     * @param note why
     * @return the grade
     */
    public static Grade pass(String note) {
        return new Grade(1, note);
    }

    /**
     * A zero score.
     *
     * @param note why
     * @return the grade
     */
    public static Grade fail(String note) {
        return new Grade(0, note);
    }

    /**
     * Whether the run passed.
     *
     * @return whether the score is 1
     */
    public boolean passed() {
        return score >= 1;
    }
}
