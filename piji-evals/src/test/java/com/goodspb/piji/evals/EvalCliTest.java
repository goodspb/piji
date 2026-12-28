package com.goodspb.piji.evals;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.ApiProvider;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.JsonNodeFactory;

class EvalCliTest {

    private static final String MODEL = "faux/faux-1";
    private static final Grader SAYS_YES =
            (workdir, run) -> run.finalText().equals("yes") ? Grade.pass("yes") : Grade.fail("no yes");

    @TempDir
    Path dir;

    private final FauxProvider faux = new FauxProvider();
    private final List<@Nullable String> keys = new ArrayList<>();
    /** The faux provider, but it notes the API key of every request. */
    private final ApiProvider provider = new ApiProvider() {
        @Override
        public Api api() {
            return faux.api();
        }

        @Override
        public AssistantEventStream stream(Model model, Context context, StreamOptions options) {
            keys.add(options.apiKey());
            return faux.stream(model, context, options);
        }
    };
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    @BeforeEach
    void createDirectories() throws IOException {
        Files.createDirectories(dir.resolve("fixture"));
        Files.createDirectories(dir.resolve("config"));
    }

    private int run(String... args) {
        var cases = List.of(new EvalCase("ask", dir.resolve("fixture"), "Say yes", SAYS_YES, Duration.ofSeconds(20)));
        return new EvalCli(new EvalCli.Environment(dir.resolve(".eval"), dir.resolve("config"),
                List.of(new ExperimentDesign("solo", "Compares nothing", cases, Variant.unchanged("default"), null),
                        new ExperimentDesign("duo", "Compares", cases, Variant.unchanged("old"),
                                Variant.unchanged("new"))),
                PijiAi.builder().provider(provider).build(), ModelRegistry.builtIn(),
                new ResultsDirectory.Build("1.2.3", "abc"),
                Clock.fixed(Instant.parse("2026-12-27T01:02:03Z"), ZoneOffset.UTC),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8))).run(List.of(args));
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void runsAnExperimentAndWritesTheReport() {
        faux.enqueue(FauxProvider.text("yes"), FauxProvider.text("no"));

        assertThat(run("solo", "--model", MODEL, "--runs", "2")).isEqualTo(EvalCli.EXIT_OK);

        Path results = dir.resolve(".eval/20261227-010203_solo");
        assertThat(out()).startsWith("2 runs, results in " + results)
                .contains("[1/2] ask | default | faux/faux-1 | run 1: passed: yes")
                .contains("[2/2] ask | default | faux/faux-1 | run 2: failed: no yes")
                .contains("Pass rate  50.0%");
        assertThat(err()).isEmpty();
        for (String file : List.of("protocol.json", "expected-runs.json", "observations.jsonl", "report.json",
                "report.txt", "sessions/default/ask/faux_faux-1_2.jsonl")) {
            assertThat(results.resolve(file)).isNotEmptyFile();
        }
    }

    @Test
    void anErroredRunWithholdsThePassRateAndFailsTheCommand() {
        faux.enqueue(FauxProvider.text("yes"), FauxProvider.failure(StopReason.ERROR, "400: bad request"));

        assertThat(run("duo", "--model", MODEL)).isEqualTo(EvalCli.EXIT_FAILURE);

        assertThat(out()).contains("ERRORED: 400: bad request", "Pass rate  withheld");
        assertThat(dir.resolve(".eval/20261227-010203_duo/report.txt")).content()
                .contains("ask | faux/faux-1 | run 1: new: 400: bad request");
    }

    @Test
    void readsOnlyKeysAndModelsFromTheUserConfiguration() throws Exception {
        Files.writeString(dir.resolve("config/auth.json"), """
                {"faux": {"type": "api_key", "key": "stored"}}""");
        Files.writeString(dir.resolve("config/AGENTS.md"), "Personal rules");
        var prompts = new ArrayList<String>();
        faux.enqueue((context, model) -> {
            prompts.add(context.messages().toString());
            return FauxProvider.text("yes");
        });
        assertThat(run("solo", "--model", MODEL)).isEqualTo(EvalCli.EXIT_OK);
        assertThat(keys).containsExactly("stored");
        assertThat(prompts).hasSize(1).first().asString().contains("Say yes").doesNotContain("Personal rules");

        Files.writeString(dir.resolve("config/auth.json"), "not json");
        assertThat(run("solo", "--model", MODEL)).isEqualTo(EvalCli.EXIT_FAILURE);
        assertThat(err()).contains("auth.json");
    }

    @Test
    void listsTheExperiments() {
        assertThat(run("--list")).isEqualTo(EvalCli.EXIT_OK);
        assertThat(out()).isEqualToNormalizingNewlines("""
                solo: Compares nothing
                  ask
                duo: Compares
                  ask
                """);
    }

    @Test
    void rejectsBadCommandLinesBeforeAnythingRuns() {
        for (String[] args : new String[][] {{}, {"solo"}, {"--model", MODEL}, {"none", "--model", MODEL},
                {"solo", "duo", "--model", MODEL}, {"solo", "--model"}, {"solo", "--model", MODEL, "--runs", "0"},
                {"solo", "--model", MODEL, "--runs", "x"}, {"solo", "--model", MODEL, "--fast"},
                {"solo", "--model", "faux/none"}, {"solo", "--model", "none"},
                {"solo", "--model", MODEL, "--model", MODEL}}) {
            err.reset();
            assertThat(run(args)).as(String.join(" ", args)).isEqualTo(EvalCli.EXIT_FAILURE);
            assertThat(err()).isNotEmpty();
        }
        err.reset();
        run("solo", "--model", "faux/none");
        assertThat(err()).isEqualToNormalizingNewlines("Error: Unknown model: faux/none\n");
        assertThat(faux.callCount()).isZero();
        assertThat(dir.resolve(".eval")).doesNotExist();
    }

    @Test
    void anInterruptStopsTheExperimentAndKeepsFinishedRuns() throws Exception {
        var secondRun = new CountDownLatch(1);
        faux.enqueue(FauxProvider.text("yes"));
        faux.enqueue((context, model) -> {
            secondRun.countDown();
            return FauxProvider.reply(FauxProvider.toolCall("bash",
                    JsonNodeFactory.instance.objectNode().put("command", "sleep 60")));
        });
        var code = new AtomicInteger();
        var worker = new Thread(() -> code.set(run("solo", "--model", MODEL, "--runs", "2")));
        worker.start();
        assertThat(secondRun.await(20, TimeUnit.SECONDS)).isTrue();
        worker.interrupt();

        assertThat(worker.join(Duration.ofSeconds(20))).isTrue();
        assertThat(code).hasValue(EvalCli.EXIT_INTERRUPTED);
        assertThat(err()).contains("Interrupted");
        assertThat(Files.readAllLines(dir.resolve(".eval/20261227-010203_solo/observations.jsonl"))).hasSize(1);
    }
}
