package com.goodspb.piji.evals;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

class EvalRunnerTest {

    private static final String MODEL = "faux/faux-1";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Grader HELLO = (dir, run) -> Files.exists(dir.resolve("hello.txt"))
            ? Grade.pass("hello.txt exists") : Grade.fail("no hello.txt");

    @TempDir
    Path dir;

    private final FauxProvider faux = new FauxProvider();
    private final EvalRunner runner = new EvalRunner(PijiAi.builder().provider(faux).build(),
            model -> model.equals(MODEL) ? Optional.of(FauxProvider.SCRIPTED) : Optional.empty(), provider -> null);
    private Path fixture;

    @BeforeEach
    void createFixture() throws IOException {
        fixture = Files.createDirectories(dir.resolve("fixture"));
        Files.createDirectory(fixture.resolve("src"));
        Files.writeString(fixture.resolve("src/a.txt"), "original");
        Files.writeString(fixture.resolve("AGENTS.md"), "Project rules");
    }

    private EvalCase evalCase(Grader grader, Duration timeout) {
        return new EvalCase("hello", fixture, "Create hello.txt", grader, timeout);
    }

    private EvalCase evalCase(Grader grader) {
        return evalCase(grader, Duration.ofSeconds(20));
    }

    private static Experiment experiment(EvalCase evalCase, @Nullable Variant treatment, int runs) {
        return new Experiment("test", List.of(evalCase), Variant.unchanged("control"), treatment, List.of(MODEL),
                runs);
    }

    private ResultsDirectory results(Experiment experiment) throws IOException {
        return ResultsDirectory.create(dir.resolve(".eval"), experiment, PlannedRun.plan(experiment),
                new ResultsDirectory.Build("1.2.3", "abc"), Instant.parse("2026-12-26T01:02:03Z"));
    }

    private List<Observation> run(Experiment experiment, ResultsDirectory results) throws Exception {
        return runner.run(experiment, PlannedRun.plan(experiment), results, observation -> { });
    }

    private Observation runOnce(EvalCase evalCase) throws Exception {
        var experiment = experiment(evalCase, null, 1);
        return run(experiment, results(experiment)).getFirst();
    }

    private static AssistantMessage write(String path, String content) {
        return FauxProvider.reply(FauxProvider.toolCall("write",
                JsonNodeFactory.instance.objectNode().put("path", path).put("content", content)));
    }

    private static AssistantMessage bash(String command) {
        return FauxProvider.reply(FauxProvider.toolCall("bash",
                JsonNodeFactory.instance.objectNode().put("command", command)));
    }

    @Test
    void gradesTheProjectTheAgentLeft() throws Exception {
        faux.enqueue(write("hello.txt", "hi"), FauxProvider.text("Done."));

        var observation = runOnce(evalCase(HELLO));

        assertThat(observation.grade()).isEqualTo(Grade.pass("hello.txt exists"));
        assertThat(observation.error()).isNull();
        var record = observation.record();
        assertThat(record.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(record.finalText()).isEqualTo("Done.");
        assertThat(record.turns()).isEqualTo(2);
        assertThat(record.toolCalls()).isEqualTo(1);
        assertThat(record.usage().totalTokens()).isPositive();
        assertThat(record.elapsed()).isPositive();
    }

    @Test
    void everyRunStartsFromAFreshCopyOfTheFixture() throws Exception {
        var seen = new ArrayList<Path>();
        Grader grader = (workdir, run) -> {
            seen.add(workdir);
            return Files.readString(workdir.resolve("src/a.txt")).equals("changed")
                    && Files.exists(workdir.resolve("hello.txt")) == (seen.size() == 1)
                    ? Grade.pass("") : Grade.fail("");
        };
        faux.enqueue(FauxProvider.reply(
                FauxProvider.toolCall("write", JsonNodeFactory.instance.objectNode()
                        .put("path", "src/a.txt").put("content", "changed")),
                FauxProvider.toolCall("write", JsonNodeFactory.instance.objectNode()
                        .put("path", "hello.txt").put("content", "x"))), FauxProvider.text("ok"));
        faux.enqueue(write("src/a.txt", "changed"), FauxProvider.text("ok"));
        var experiment = experiment(evalCase(grader), null, 2);

        assertThat(run(experiment, results(experiment)))
                .allSatisfy(o -> assertThat(o.grade()).isEqualTo(Grade.pass("")));

        assertThat(seen).doesNotHaveDuplicates().allSatisfy(path -> assertThat(path.getParent()).doesNotExist());
        assertThat(fixture.resolve("src/a.txt")).hasContent("original");
        assertThat(fixture.resolve("hello.txt")).doesNotExist();
    }

    @Test
    void appliesTheVariantToTheDefaultConfiguration() throws Exception {
        var prompts = new ArrayList<String>();
        for (int i = 0; i < 2; i++) {
            faux.enqueue((context, model) -> {
                prompts.add(context.messages().getFirst().toString());
                return FauxProvider.text("ok");
            });
        }
        var experiment = experiment(evalCase((d, r) -> Grade.pass("")),
                new Variant("polite", options -> options.appendSystemPrompt("Say please.")), 1);

        run(experiment, results(experiment));

        assertThat(prompts).hasSize(2).allSatisfy(prompt -> assertThat(prompt).contains("Project rules"));
        assertThat(prompts.get(0)).doesNotContain("Say please.");
        assertThat(prompts.get(1)).contains("Say please.");
    }

    @Test
    void aVariantCanChangeTheToolsAndFailedCallsAreCounted() throws Exception {
        faux.enqueue(write("hello.txt", "hi"), FauxProvider.text("ok"));
        faux.enqueue(write("hello.txt", "hi"), FauxProvider.text("ok"));
        var experiment = experiment(evalCase(HELLO), Variant.withTools("no-write",
                tools -> tools.stream().filter(tool -> !tool.name().equals("write")).toList()), 1);

        var observations = run(experiment, results(experiment));

        assertThat(observations).extracting(o -> o.record().toolCalls()).containsExactly(1, 1);
        assertThat(observations).extracting(o -> o.record().toolErrors()).containsExactly(0, 1);
        assertThat(observations.get(1).toJson().path("toolErrors").asInt()).isEqualTo(1);
    }

    @Test
    void commandsGetAnEmptyHomeAndNoSecrets() throws Exception {
        faux.enqueue(bash("echo \"$HOME\" > home.txt; ls -A \"$HOME\" >> home.txt; env > env.txt"),
                FauxProvider.text("ok"));
        var home = new ArrayList<String>();
        var env = new ArrayList<String>();

        runOnce(evalCase((workdir, run) -> {
            home.addAll(Files.readAllLines(workdir.resolve("home.txt")));
            env.addAll(Files.readAllLines(workdir.resolve("env.txt")));
            return Grade.pass(workdir.getParent().toString());
        }));

        assertThat(home).hasSize(1).first().asString().endsWith("/home")
                .isNotEqualTo(System.getProperty("user.home"));
        // The build sets PIJI_EVAL_TEST_API_KEY for this test.
        assertThat(System.getenv("PIJI_EVAL_TEST_API_KEY")).isNotNull();
        assertThat(env).anyMatch(line -> line.startsWith("PATH="))
                .noneMatch(line -> line.contains("API_KEY"));
    }

    @Test
    void anErroredRunIsRecordedWithItsNumbersAndTheRestGoOn() throws Exception {
        faux.enqueue(write("hello.txt", "hi"), FauxProvider.failure(StopReason.ERROR, "400: overloaded"));
        faux.enqueue(write("hello.txt", "hi"), FauxProvider.text("Done."));
        var experiment = experiment(evalCase(HELLO), null, 2);
        var results = results(experiment);

        var observations = run(experiment, results);

        assertThat(observations.get(0).grade()).isNull();
        assertThat(observations.get(0).error()).isEqualTo("400: overloaded");
        assertThat(observations.get(0).record().toolCalls()).isEqualTo(1);
        assertThat(observations.get(0).record().usage().totalTokens()).isPositive();
        assertThat(observations.get(1).grade()).isNotNull();
        assertThat(results.path().resolve("sessions/control/hello/faux_faux-1_1.jsonl")).isNotEmptyFile();
    }

    @Test
    void aTruncatedAnswerIsAnErrorNotAZero() throws Exception {
        faux.enqueue(FauxProvider.reply(StopReason.LENGTH, FauxProvider.text("cut").content().getFirst()));
        assertThat(runOnce(evalCase(HELLO)).error()).isEqualTo("The last response hit the output limit");
    }

    @Test
    void aGraderThatThrowsMakesTheRunErrored() throws Exception {
        faux.enqueue(FauxProvider.text("ok"));
        var observation = runOnce(evalCase((d, r) -> {
            throw new IOException("cannot run the tests");
        }));
        assertThat(observation.grade()).isNull();
        assertThat(observation.error()).isEqualTo("cannot run the tests");
    }

    @Test
    void aRunPastItsTimeoutIsStopped() throws Exception {
        faux.enqueue(bash("sleep 60"));
        long start = System.nanoTime();

        var observation = runOnce(evalCase(HELLO, Duration.ofSeconds(1)));

        assertThat(observation.error()).isEqualTo("Timed out after 1 seconds");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    }

    @Test
    void recordsThePlanBeforeRunningAndEveryRunAfter() throws Exception {
        var experiment = experiment(evalCase(HELLO), Variant.unchanged("treatment"), 1);
        var results = results(experiment);
        assertThat(results.path().getFileName()).hasToString("20261226-010203_test");
        JsonNode expected = MAPPER.readTree(results.path().resolve("expected-runs.json").toFile());
        assertThat(expected).hasSize(2);
        assertThat(expected.get(1).path("variant").asString()).isEqualTo("treatment");
        JsonNode protocol = MAPPER.readTree(results.path().resolve("protocol.json").toFile());
        assertThat(protocol.path("commit").asString()).isEqualTo("abc");
        assertThat(protocol.path("version").asString()).isEqualTo("1.2.3");

        faux.enqueue(write("hello.txt", "hi"), FauxProvider.text("Done."), FauxProvider.text("I will not."));
        run(experiment, results);

        List<JsonNode> lines;
        try (Stream<String> text = Files.lines(results.path().resolve("observations.jsonl"))) {
            lines = text.map(MAPPER::readTree).toList();
        }
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0).path("outcome").asString()).isEqualTo("scored");
        assertThat(lines.get(0).path("score").asDouble()).isEqualTo(1);
        assertThat(lines.get(0).path("stopReason").asString()).isEqualTo("stop");
        assertThat(lines.get(0).path("tokens").path("total").asLong()).isPositive();
        // The faux model has no prices, so there is no cost, rather than a cost of 0.
        assertThat(lines.get(0).has("costUsd")).isFalse();
        assertThat(lines.get(1).path("score").asDouble(-1)).isZero();
    }

    @Test
    void refusesToStartWithAnUnknownModelOrFixture() throws Exception {
        var unknown = new Experiment("test", List.of(evalCase(HELLO)), Variant.unchanged("control"), null,
                List.of("faux/none"), 1);
        assertThatIllegalArgumentException().isThrownBy(() -> run(unknown, results(unknown)))
                .withMessage("Unknown model: faux/none");
        var missing = new Experiment("missing", List.of(new EvalCase("gone", dir.resolve("gone"), "Do it", HELLO,
                Duration.ofSeconds(1))), Variant.unchanged("control"), null, List.of(MODEL), 1);
        assertThatIllegalArgumentException().isThrownBy(() -> run(missing, results(missing)))
                .withMessageContaining("Case gone has no fixture directory");
        assertThat(faux.callCount()).isZero();
    }
}
