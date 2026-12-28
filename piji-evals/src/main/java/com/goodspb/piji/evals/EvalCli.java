package com.goodspb.piji.evals;

import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.coding.AuthStorage;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/** The command: runs one experiment, prints its progress and writes the report. */
final class EvalCli {

    static final int EXIT_OK = 0;
    static final int EXIT_FAILURE = 1;
    static final int EXIT_INTERRUPTED = 130;

    private final Environment environment;

    EvalCli(Environment environment) {
        this.environment = environment;
    }

    /**
     * What the command works with.
     *
     * @param results the directory for all results
     * @param userConfig {@code ~/.piji}; only its keys and models are read
     * @param experiments the known experiments
     * @param ai calls the models
     * @param builtInModels the models known without a {@code models.json}
     * @param build the code under test
     * @param clock the time, for the name of the results
     * @param out where progress and the report go
     * @param err where problems go
     */
    record Environment(Path results, Path userConfig, List<ExperimentDesign> experiments, PijiAi ai,
            ModelRegistry builtInModels, ResultsDirectory.Build build, Clock clock, PrintStream out,
            PrintStream err) {}

    /** Returns the exit code: 0 only if every planned run has a score, whatever the score is. */
    int run(List<String> args) {
        try {
            EvalArgs parsed = EvalArgs.parse(args);
            String name = parsed.experiment();
            return name == null ? list() : run(find(name).with(parsed.models(), parsed.runs()));
        } catch (EvalArgs.UsageException e) {
            environment.err().println(e.getMessage() + "\n\n" + EvalArgs.USAGE);
        } catch (InterruptedException e) {
            environment.err().println("Interrupted. Finished runs are in observations.jsonl.");
            return EXIT_INTERRUPTED;
        } catch (AuthStorage.AuthException | IllegalArgumentException e) {
            environment.err().println("Error: " + e.getMessage());
        } catch (IOException e) {
            // With the type: the message of many of these is only a path.
            environment.err().println("Error: " + e);
        }
        return EXIT_FAILURE;
    }

    private int list() {
        for (ExperimentDesign design : environment.experiments()) {
            environment.out().println(design.name() + ": " + design.description());
            design.cases().forEach(evalCase -> environment.out().println("  " + evalCase.id()));
        }
        return EXIT_OK;
    }

    private ExperimentDesign find(String name) throws EvalArgs.UsageException {
        return environment.experiments().stream().filter(design -> design.name().equals(name)).findFirst()
                .orElseThrow(() -> new EvalArgs.UsageException("Unknown experiment: " + name));
    }

    private int run(Experiment experiment) throws IOException, AuthStorage.AuthException, InterruptedException {
        AuthStorage auth = AuthStorage.load(environment.userConfig().resolve("auth.json"));
        ModelRegistry registry = registry();
        for (String model : experiment.models()) {
            // Before the results directory is created.
            if (registry.find(model).isEmpty()) {
                throw new IllegalArgumentException("Unknown model: " + model);
            }
        }
        List<PlannedRun> plan = PlannedRun.plan(experiment);
        var results = ResultsDirectory.create(environment.results(), experiment, plan, environment.build(),
                environment.clock().instant());
        environment.out().println(plan.size() + " runs, results in " + results.path());
        var finished = new AtomicInteger();
        List<Observation> observations = new EvalRunner(environment.ai(), registry::find, auth::apiKey)
                .run(experiment, plan, results, observation -> environment.out().println(
                        "[" + finished.incrementAndGet() + "/" + plan.size() + "] " + progress(observation)));
        Report report = Report.of(experiment, plan, observations);
        results.write(report);
        environment.out().println();
        environment.out().print(report.toText());
        return report.complete() ? EXIT_OK : EXIT_FAILURE;
    }

    private ModelRegistry registry() throws IOException {
        Path models = environment.userConfig().resolve("models.json");
        return Files.isRegularFile(models) ? environment.builtInModels().withOverrides(models)
                : environment.builtInModels();
    }

    private static String progress(Observation observation) {
        return observation.run() + ": " + ReportText.shorten(outcome(observation.grade(), observation.error()))
                + " (" + observation.record().elapsed().toSeconds() + " s)";
    }

    private static String outcome(@Nullable Grade grade, @Nullable String error) {
        if (grade == null) {
            return "ERRORED: " + error;
        }
        return (grade.passed() ? "passed: " : "failed: ") + grade.note();
    }
}
