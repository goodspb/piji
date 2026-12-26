package com.goodspb.piji.evals;

import com.goodspb.piji.coding.SessionOptions;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * One configuration of the harness: the base configuration with one thing changed.
 *
 * @param name a short name, unique in its experiment
 * @param configure changes the base options; called for every run
 */
public record Variant(String name, UnaryOperator<SessionOptions.Builder> configure) {

    /** Checks the name. */
    public Variant {
        Names.check("A variant name", name);
        Objects.requireNonNull(configure, "configure");
    }

    /**
     * The base configuration, unchanged.
     *
     * @param name its name
     * @return the variant
     */
    public static Variant unchanged(String name) {
        return new Variant(name, UnaryOperator.identity());
    }
}
