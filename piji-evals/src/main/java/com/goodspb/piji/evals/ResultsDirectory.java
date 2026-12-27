package com.goodspb.piji.evals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Where an experiment's results go. Every file is written as soon as its content is known. */
public final class ResultsDirectory {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final Path path;

    private ResultsDirectory(Path path) {
        this.path = path;
    }

    /**
     * What was measured, to tell later which code produced a result.
     *
     * @param version piji's version
     * @param commit the git commit, or {@code null} if unknown
     */
    public record Build(String version, @Nullable String commit) {}

    /**
     * Creates the directory {@code <timestamp>_<experiment>} and writes the protocol and the plan into it.
     *
     * @param root the directory for all results, usually {@code .eval}
     * @param experiment the experiment
     * @param plan its runs
     * @param build the code under test
     * @param now the start time
     * @return the directory
     * @throws IOException if it cannot be written, or exists already
     */
    public static ResultsDirectory create(Path root, Experiment experiment, List<PlannedRun> plan, Build build,
            Instant now) throws IOException {
        Files.createDirectories(root);
        var results = new ResultsDirectory(
                Files.createDirectory(root.resolve(TIMESTAMP.format(now) + "_" + experiment.name())));
        results.write("protocol.json", protocol(experiment, build, now));
        results.write("expected-runs.json", expectedRuns(plan));
        return results;
    }

    /**
     * The directory.
     *
     * @return its path
     */
    public Path path() {
        return path;
    }

    /**
     * Writes {@code report.txt} and {@code report.json}.
     *
     * @param report the report
     * @throws IOException if they cannot be written
     */
    public void write(Report report) throws IOException {
        Files.writeString(path.resolve("report.txt"), report.toText());
        write("report.json", report.toJson());
    }

    /** Appends a finished run, so an interrupted experiment keeps what it had. */
    void append(Observation observation) throws IOException {
        Files.writeString(path.resolve("observations.jsonl"),
                MAPPER.writeValueAsString(observation.toJson()) + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Where to keep the session file of a run. */
    Path sessionFile(PlannedRun run) {
        // Model ids may contain slashes and colons.
        String model = run.model().replaceAll("[^A-Za-z0-9.-]", "_");
        return path.resolve("sessions").resolve(run.variant()).resolve(run.caseId())
                .resolve(model + "_" + run.run() + ".jsonl");
    }

    private void write(String name, JsonNode json) throws IOException {
        Files.writeString(path.resolve(name),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(json) + "\n");
    }

    private static ObjectNode protocol(Experiment experiment, Build build, Instant now) {
        ObjectNode json = JsonNodeFactory.instance.objectNode();
        json.put("experiment", experiment.name()).put("startedAt", now.toString()).put("version", build.version());
        if (build.commit() != null) {
            json.put("commit", build.commit());
        }
        json.put("control", experiment.control().name());
        if (experiment.treatment() != null) {
            json.put("treatment", experiment.treatment().name());
        }
        json.put("runsPerVariant", experiment.runsPerVariant());
        ArrayNode models = json.putArray("models");
        experiment.models().forEach(models::add);
        ArrayNode cases = json.putArray("cases");
        for (EvalCase evalCase : experiment.cases()) {
            cases.addObject().put("id", evalCase.id()).put("task", evalCase.task())
                    .put("timeoutSeconds", evalCase.timeout().toSeconds());
        }
        return json;
    }

    private static ArrayNode expectedRuns(List<PlannedRun> plan) {
        ArrayNode json = JsonNodeFactory.instance.arrayNode();
        for (PlannedRun run : plan) {
            json.addObject().put("case", run.caseId()).put("variant", run.variant()).put("model", run.model())
                    .put("run", run.run());
        }
        return json;
    }
}
