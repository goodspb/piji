package com.goodspb.piji.examples.extension;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.provider.FauxProvider;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExtensionDemoTest {

    @TempDir
    Path dir;

    @Test
    void theScriptedRunUsesEveryPartOfTheExtension() throws Exception {
        Files.createDirectory(dir.resolve("build"));
        var output = new ByteArrayOutputStream();

        var session = ExtensionDemo.run(PijiAi.builder().provider(ExtensionDemo.scriptedFaux()).build(),
                FauxProvider.SCRIPTED, dir, ExtensionDemo.DEFAULT_PROMPT,
                new PrintStream(output, true, StandardCharsets.UTF_8));

        assertThat(dir.resolve("build")).exists();
        assertThat(session.systemPrompt()).contains("- todo: Keep a todo list for multi-step tasks");
        assertThat(output.toString(StandardCharsets.UTF_8).lines()).containsExactly(
                "user: Clean the build directory, then plan the release as todos.",
                "tool bash (error): rm -rf is blocked by the todo extension; delete files one by one",
                "tool todo: Added 1. Bump the version ...",
                "tool todo: Added 2. Tag the release ...",
                "tool todo: [x] 1. Bump the version ...",
                "assistant: I could not clean the build directory, but the release plan is in the todo list.",
                "[todo] 3 turns, 4 tool calls, 1 open todos",
                "/todos",
                "[x] 1. Bump the version",
                "[ ] 2. Tag the release");
    }

    @Test
    void theGuardCatchesRecursiveForcedRemovalsOnly() {
        assertThat(TodoExtension.isRmRf("rm -rf build")).isTrue();
        assertThat(TodoExtension.isRmRf("rm -r -f build")).isTrue();
        assertThat(TodoExtension.isRmRf("cd x && rm -Rf y")).isTrue();
        assertThat(TodoExtension.isRmRf("rm --recursive --force y")).isTrue();
        assertThat(TodoExtension.isRmRf("rm -r build")).isFalse();
        assertThat(TodoExtension.isRmRf("rm -f a.txt")).isFalse();
        // Words, not a shell parser: an echoed rm -rf counts too.
        assertThat(TodoExtension.isRmRf("echo rm -rf")).isTrue();
    }
}
