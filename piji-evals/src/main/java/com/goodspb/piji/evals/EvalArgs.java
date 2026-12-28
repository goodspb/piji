package com.goodspb.piji.evals;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The command line.
 *
 * @param experiment the experiment to run, or {@code null} to list them all
 * @param models the models to run with
 * @param runs how often each variant runs each case with each model
 */
record EvalArgs(@Nullable String experiment, List<String> models, int runs) {

    static final String USAGE = """
            Usage: ./gradlew :piji-evals:run --args="<experiment> --model <provider/id> [--runs <n>]"
                   ./gradlew :piji-evals:run --args="--list"

              --model <provider/id>  the model to run with; repeat it for several models
              --runs <n>             runs per case, variant and model (default 1)
              --list                 list the experiments
            """;

    /** Thrown for a command line that makes no sense. */
    static final class UsageException extends Exception {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    static EvalArgs parse(List<String> args) throws UsageException {
        String experiment = null;
        var models = new ArrayList<String>();
        int runs = 1;
        boolean list = false;
        for (Iterator<String> rest = args.iterator(); rest.hasNext();) {
            String arg = rest.next();
            switch (arg) {
                case "--list" -> list = true;
                case "--model" -> models.add(value(arg, rest));
                case "--runs" -> runs = positive(arg, value(arg, rest));
                default -> {
                    if (arg.startsWith("-")) {
                        throw new UsageException("Unknown option: " + arg);
                    }
                    if (experiment != null) {
                        throw new UsageException("Only one experiment can run at a time");
                    }
                    experiment = arg;
                }
            }
        }
        if (list) {
            return new EvalArgs(null, List.of(), runs);
        }
        if (experiment == null) {
            throw new UsageException("No experiment given");
        }
        if (models.isEmpty()) {
            throw new UsageException("No --model given");
        }
        return new EvalArgs(experiment, List.copyOf(models), runs);
    }

    private static String value(String option, Iterator<String> rest) throws UsageException {
        if (!rest.hasNext()) {
            throw new UsageException(option + " needs a value");
        }
        return rest.next();
    }

    private static int positive(String option, String value) throws UsageException {
        try {
            int number = Integer.parseInt(value);
            if (number > 0) {
                return number;
            }
        } catch (NumberFormatException e) {
            // Reported below, like a number that is too small.
        }
        throw new UsageException(option + " must be a positive number, but is \"" + value + "\"");
    }
}
