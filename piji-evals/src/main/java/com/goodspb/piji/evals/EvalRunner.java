package com.goodspb.piji.evals;

import com.goodspb.piji.ai.ApiKeyResolver;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.AgentSession;
import com.goodspb.piji.coding.CodingTools;
import com.goodspb.piji.coding.ContextFiles;
import com.goodspb.piji.coding.SessionOptions;
import com.goodspb.piji.coding.session.SessionManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Runs an experiment, one run after another. A run that fails or times out is recorded as errored and the rest go on.
 */
public final class EvalRunner {

    private final PijiAi ai;
    private final Function<String, Optional<Model>> models;
    private final ApiKeyResolver apiKeys;

    /**
     * Creates a runner.
     *
     * @param ai calls the models
     * @param models finds a model by {@code provider/id}
     * @param apiKeys asked for a provider's key before the environment
     */
    public EvalRunner(PijiAi ai, Function<String, Optional<Model>> models, ApiKeyResolver apiKeys) {
        this.ai = ai;
        this.models = models;
        this.apiKeys = apiKeys;
    }

    /**
     * Runs a whole plan.
     *
     * @param experiment the experiment
     * @param plan its runs, from {@link PlannedRun#plan}
     * @param results where to record them
     * @param progress told about every finished run
     * @return the outcome of every run, in order
     * @throws IllegalArgumentException if a model or a fixture does not exist; nothing has run then
     * @throws IOException if the results cannot be written
     * @throws InterruptedException if the thread is interrupted; finished runs stay recorded
     */
    public List<Observation> run(Experiment experiment, List<PlannedRun> plan, ResultsDirectory results,
            Consumer<Observation> progress) throws IOException, InterruptedException {
        Map<String, Model> resolved = resolveModels(experiment);
        var cases = new HashMap<String, EvalCase>();
        for (EvalCase evalCase : experiment.cases()) {
            if (!Files.isDirectory(evalCase.fixture())) {
                throw new IllegalArgumentException(
                        "Case " + evalCase.id() + " has no fixture directory at " + evalCase.fixture());
            }
            cases.put(evalCase.id(), evalCase);
        }
        var variants = new HashMap<String, Variant>();
        experiment.variants().forEach(variant -> variants.put(variant.name(), variant));

        var observations = new ArrayList<Observation>();
        for (PlannedRun run : plan) {
            Observation observation = runOne(run, cases.get(run.caseId()), variants.get(run.variant()),
                    resolved.get(run.model()), results.sessionFile(run));
            results.append(observation);
            observations.add(observation);
            progress.accept(observation);
        }
        return List.copyOf(observations);
    }

    private Map<String, Model> resolveModels(Experiment experiment) {
        var resolved = new HashMap<String, Model>();
        for (String reference : experiment.models()) {
            resolved.put(reference, models.apply(reference)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown model: " + reference)));
        }
        return resolved;
    }

    private Observation runOne(PlannedRun run, EvalCase evalCase, Variant variant, Model model, Path sessionFile)
            throws InterruptedException {
        var tally = new AtomicReference<>(RunTally.EMPTY);
        var elapsed = new AtomicReference<>(Duration.ZERO);
        Grade grade = null;
        String error = null;
        try (RunSandbox sandbox = RunSandbox.create(evalCase.fixture())) {
            var sessions = SessionManager.create(sandbox.workdir(), sandbox.sessions());
            try {
                AgentSession session = AgentSession.create(options(sandbox, variant, model, sessions));
                session.subscribe(event -> tally.updateAndGet(t -> t.with(event)));
                session.subscribeCompaction(event -> tally.updateAndGet(t -> t.with(event)));
                error = prompt(session, evalCase, elapsed);
                RunRecord record = tally.get().toRecord(model, elapsed.get());
                if (error == null) {
                    error = unfinished(record);
                }
                if (error == null) {
                    grade = evalCase.grader().grade(sandbox.workdir(), record);
                }
            } finally {
                keepSession(sessions.sessionFile(), sessionFile);
            }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            // Also when only the cleanup failed: something is wrong with this run, so it must not count.
            grade = null;
            error = describe(e);
        }
        return new Observation(run, grade, error, tally.get().toRecord(model, elapsed.get()));
    }

    /**
     * What the CLI uses by default, without the user's own settings, skills or context files: only the project's
     * context files are read.
     */
    private SessionOptions options(RunSandbox sandbox, Variant variant, Model model, SessionManager sessions) {
        SessionOptions.Builder base = SessionOptions.builder(model)
                .ai(ai)
                .apiKeys(apiKeys)
                .cwd(sandbox.workdir())
                .tools(variant.tools().apply(CodingTools.defaults(sandbox.shell())))
                .thinking(model.reasoning() ? ThinkingLevel.MEDIUM : ThinkingLevel.OFF)
                .contextFiles(ContextFiles.load(sandbox.workdir(), sandbox.home().resolve(".piji"), warning -> { }));
        return variant.configure().apply(base).sessionManager(sessions).build();
    }

    /** Sends the task and waits; returns what went wrong, if anything. */
    private static @Nullable String prompt(AgentSession session, EvalCase evalCase, AtomicReference<Duration> elapsed)
            throws InterruptedException {
        long start = System.nanoTime();
        try {
            session.prompt(evalCase.task()).get(evalCase.timeout().toMillis(), TimeUnit.MILLISECONDS);
            return null;
        } catch (TimeoutException e) {
            stop(session);
            return "Timed out after " + evalCase.timeout().toSeconds() + " seconds";
        } catch (ExecutionException e) {
            return describe(e.getCause() == null ? e : e.getCause());
        } catch (InterruptedException e) {
            stop(session);
            throw e;
        } finally {
            elapsed.set(Duration.ofNanos(System.nanoTime() - start));
        }
    }

    /** Stops the agent and its commands before their directory is deleted. */
    private static void stop(AgentSession session) {
        session.abort();
        session.waitForIdle();
    }

    /** A run counts only if the model ended it; a failed request or a response cut short is not the agent's answer. */
    private static @Nullable String unfinished(RunRecord record) {
        StopReason reason = record.stopReason();
        if (reason == null) {
            return "The run ended without a response";
        }
        return switch (reason) {
            case STOP, TOOL_USE -> null;
            case LENGTH -> "The last response hit the output limit";
            case ERROR, ABORTED -> record.errorMessage() == null
                    ? "The last response ended with " + reason : record.errorMessage();
        };
    }

    private static void keepSession(@Nullable Path from, Path to) throws IOException {
        if (from != null && Files.exists(from)) {
            Files.createDirectories(to.getParent());
            Files.move(from, to);
        }
    }

    private static String describe(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
