package com.goodspb.piji.evals;

import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.SessionOptions;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * One configuration of the harness: the base configuration with one thing changed.
 *
 * @param name a short name, unique in its experiment
 * @param configure changes the base options; called for every run
 * @param tools changes the default tools; called for every run
 */
public record Variant(String name, UnaryOperator<SessionOptions.Builder> configure,
        UnaryOperator<List<CodingTool>> tools) {

    /** Checks the name. */
    public Variant {
        Names.check("A variant name", name);
        Objects.requireNonNull(configure, "configure");
        Objects.requireNonNull(tools, "tools");
    }

    /**
     * A variant with the default tools.
     *
     * @param name a short name, unique in its experiment
     * @param configure changes the base options; called for every run
     */
    public Variant(String name, UnaryOperator<SessionOptions.Builder> configure) {
        this(name, configure, UnaryOperator.identity());
    }

    /**
     * A variant that differs only in its tools.
     *
     * @param name its name
     * @param tools changes the default tools, whose bash uses the run's own shell
     * @return the variant
     */
    public static Variant withTools(String name, UnaryOperator<List<CodingTool>> tools) {
        return new Variant(name, UnaryOperator.identity(), tools);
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
