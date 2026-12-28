package com.goodspb.piji.evals.experiments;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.coding.CodingTools;
import com.goodspb.piji.evals.EvalCase;
import com.goodspb.piji.evals.ExperimentDesign;
import com.goodspb.piji.evals.Grade;
import com.goodspb.piji.evals.RunRecord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every task must fail when nothing was done and pass when it was done right. */
class EditShapeTest {

    private static final ExperimentDesign DESIGN = EditShape.design(Path.of("cases").toAbsolutePath());

    @TempDir
    Path workdir;

    private EvalCase open(String id) throws IOException {
        EvalCase evalCase = DESIGN.cases().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
        try (var files = Files.list(evalCase.fixture())) {
            for (Path file : files.toList()) {
                Files.copy(file, workdir.resolve(file.getFileName().toString()));
            }
        }
        return evalCase;
    }

    private Grade grade(EvalCase evalCase) throws Exception {
        return evalCase.grader().grade(workdir, new RunRecord(StopReason.STOP, null, "", 1, 0, 0, Usage.EMPTY, false,
                Duration.ofSeconds(1)));
    }

    private void replace(String file, String from, String to) throws IOException {
        Path path = workdir.resolve(file);
        String text = Files.readString(path);
        assertThat(text).contains(from);
        Files.writeString(path, text.replace(from, to));
    }

    @Test
    void onlyTheEditToolDiffers() {
        var tools = CodingTools.defaults();
        var treatment = DESIGN.treatment();
        assertThat(treatment).isNotNull();
        assertThat(treatment.tools().apply(tools)).isEqualTo(tools);
        var changed = DESIGN.control().tools().apply(tools);
        assertThat(changed).hasSize(4);
        assertThat(changed.get(2)).isInstanceOf(SingleEditTool.class);
        assertThat(List.of(changed.get(0), changed.get(1), changed.get(3)))
                .containsExactly(tools.get(0), tools.get(1), tools.get(3));
    }

    @Test
    void oneChange() throws Exception {
        EvalCase evalCase = open("one-change");
        assertThat(grade(evalCase).passed()).isFalse();
        replace("services.yaml", "  port: 8106\n  replicas: 3\n  timeout_ms: 5000",
                "  port: 8106\n  replicas: 3\n  timeout_ms: 8000");
        assertThat(grade(evalCase).passed()).isTrue();
    }

    @Test
    void manySettings() throws Exception {
        EvalCase evalCase = open("many-settings");
        assertThat(evalCase.task()).contains("- billing: timeout_ms 12000");
        Path yaml = workdir.resolve("services.yaml");
        String original = Files.readString(yaml);
        assertThat(grade(evalCase).note()).contains("line 6 is \"  replicas: 3\" but should be \"  replicas: 6\"");
        String right = EditShape.changed(original, EditShape.MANY_SETTINGS);
        assertThat(right.lines().filter(line -> !original.contains(line))).hasSize(EditShape.MANY_SETTINGS.size());
        Files.writeString(yaml, right.replace("retries: 4", "retries: 4  "));
        assertThat(grade(evalCase).passed()).isTrue();
        Files.writeString(yaml, right + "# note\n");
        assertThat(grade(evalCase).passed()).isFalse();
    }

    @Test
    void updateDocs() throws Exception {
        EvalCase evalCase = open("update-docs");
        assertThat(grade(evalCase).passed()).isFalse();
        replace("GUIDE.md", "7400", "7450");
        replace("GUIDE.md", "256 KB", "1 MB");
        replace("GUIDE.md", "RELAY_HOME", "RELAY_DIR");
        replace("GUIDE.md", "/health", "/healthz");
        replace("GUIDE.md", "relay push", "relay send");
        replace("GUIDE.md", "relay send-config", "relay push-config");
        replace("GUIDE.md", "code 4,", "code 75,");
        replace("GUIDE.md", "| 4 | timeout", "| 75 | timeout");
        replace("GUIDE.md", "retention | 3 days", "retention | 7 days");
        assertThat(grade(evalCase).note()).contains("The server deletes a message after 3 days");
        replace("GUIDE.md", "message after 3 days", "message after 7 days");
        assertThat(grade(evalCase).passed()).isTrue();
        replace("GUIDE.md", "3 days", "7 days");
        assertThat(grade(evalCase).note()).contains("backup");
    }

    @Test
    void exitCodes() throws Exception {
        EvalCase evalCase = open("exit-codes");
        assertThat(grade(evalCase).passed()).isFalse();
        replaceExit("Missing argument\" >&2", 3);
        replaceExit("No such task: $1\" >&2", 4);
        replaceExit("is already done\" >&2", 5);
        replaceExit("Unknown command: $command\" >&2", 2);
        assertThat(grade(evalCase).passed()).isFalse();
        replaceExit("Unknown priority: $2\" >&2", 6);
        assertThat(grade(evalCase).passed()).isTrue();
        replace("tasks.sh", "$id|$state|$2|$text", "$id|$state|$2|");
        assertThat(grade(evalCase).passed()).isFalse();
    }

    private void replaceExit(String message, int code) throws IOException {
        Path script = workdir.resolve("tasks.sh");
        Files.writeString(script, Files.readString(script).replaceAll(
                "(" + Pattern.quote(message) + "\\s+exit) 1", "$1 " + code));
    }
}
