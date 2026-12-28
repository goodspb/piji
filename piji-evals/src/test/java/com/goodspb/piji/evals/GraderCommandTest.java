package com.goodspb.piji.evals;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GraderCommandTest {

    @TempDir
    Path dir;

    @Test
    void tellsWhetherTheScriptSucceeded() throws Exception {
        assertThat(GraderCommand.succeeds(dir, "[ \"$1\" = 'a b' ]", "a b")).isTrue();
        assertThat(GraderCommand.succeeds(dir, "exit 3")).isFalse();
    }

    @Test
    void scriptsSeeNoSecretsAndNotTheRealHome() throws Exception {
        // The build sets this variable for the tests.
        assertThat(System.getenv("PIJI_EVAL_TEST_API_KEY")).isNotNull();
        assertThat(GraderCommand.succeeds(dir, "[ -z \"$PIJI_EVAL_TEST_API_KEY\" ] && [ \"$HOME\" = \"$1\" ]",
                dir.toString())).isTrue();
    }

    @Test
    void aScriptThatHangsIsStoppedAndFails() throws Exception {
        long start = System.nanoTime();
        assertThat(GraderCommand.succeeds(Duration.ofMillis(300), dir, "sleep 60; true")).isFalse();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    }
}
