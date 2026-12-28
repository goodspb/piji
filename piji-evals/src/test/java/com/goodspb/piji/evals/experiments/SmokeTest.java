package com.goodspb.piji.evals.experiments;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.evals.EvalCase;
import com.goodspb.piji.evals.Grade;
import com.goodspb.piji.evals.RunRecord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Every task must fail when nothing was done and pass when it was done right. */
class SmokeTest {

    @TempDir
    Path workdir;

    private EvalCase open(String id) throws IOException {
        EvalCase evalCase = Smoke.design(Path.of("cases").toAbsolutePath()).cases().stream()
                .filter(c -> c.id().equals(id)).findFirst().orElseThrow();
        List<Path> files;
        try (var tree = Files.walk(evalCase.fixture())) {
            files = tree.filter(Files::isRegularFile).toList();
        }
        for (Path file : files) {
            Path copy = workdir.resolve(evalCase.fixture().relativize(file).toString());
            Files.createDirectories(copy.getParent());
            Files.copy(file, copy);
        }
        return evalCase;
    }

    private Grade grade(EvalCase evalCase, String answer) throws Exception {
        return evalCase.grader().grade(workdir, new RunRecord(StopReason.STOP, null, answer, 1, 0, 0, Usage.EMPTY,
                false, Duration.ofSeconds(1)));
    }

    private void replace(String file, String from, String to) throws IOException {
        Path path = workdir.resolve(file);
        Files.writeString(path, Files.readString(path).replace(from, to));
    }

    @Test
    void createFile() throws Exception {
        EvalCase evalCase = open("create-file");
        assertThat(grade(evalCase, "").passed()).isFalse();
        Files.writeString(workdir.resolve("hello.txt"), "Hello!\n");
        assertThat(grade(evalCase, "").passed()).isFalse();
        Files.writeString(workdir.resolve("hello.txt"), "Hello, piji!\n");
        assertThat(grade(evalCase, "").passed()).isTrue();
    }

    @Test
    void fixBug() throws Exception {
        EvalCase evalCase = open("fix-bug");
        assertThat(grade(evalCase, "").note()).isEqualTo("test.sh still fails");
        Files.writeString(workdir.resolve("test.sh"), "exit 0");
        assertThat(grade(evalCase, "").note()).isEqualTo("test.sh still fails");
        String original = Files.readString(workdir.resolve("total.sh"));
        Files.writeString(workdir.resolve("total.sh"), "echo 1225");
        assertThat(grade(evalCase, "").note()).isEqualTo("total.sh is wrong for other data");
        Files.writeString(workdir.resolve("total.sh"), original);
        replace("total.sh", "total=$amount", "total=$((total + amount))");
        assertThat(grade(evalCase, "").passed()).isTrue();
    }

    @Test
    void renameFunction() throws Exception {
        EvalCase evalCase = open("rename-function");
        assertThat(grade(evalCase, "").passed()).isFalse();
        replace("lib/money.sh", "fmt_amt", "format_amount");
        replace("invoice.sh", "fmt_amt", "format_amount");
        assertThat(grade(evalCase, "").note()).startsWith("refund.sh");
        replace("refund.sh", "fmt_amt", "format_amount");
        assertThat(grade(evalCase, "").passed()).isTrue();
        replace("refund.sh", "499", "500");
        assertThat(grade(evalCase, "").note()).isEqualTo("the output changed");
    }

    @Test
    void findSetting() throws Exception {
        EvalCase evalCase = open("find-setting");
        assertThat(grade(evalCase, "8080").passed()).isFalse();
        assertThat(grade(evalCase, "8080, or 9143 in staging").passed()).isFalse();
        assertThat(grade(evalCase, "**9143**").passed()).isTrue();
    }
}
