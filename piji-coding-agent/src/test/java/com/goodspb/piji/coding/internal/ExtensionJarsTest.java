package com.goodspb.piji.coding.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.coding.extension.PijiExtension;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(60)
class ExtensionJarsTest {

    @TempDir
    Path cwd;

    @TempDir
    Path agentDir;

    @TempDir
    Path scratch;

    private final List<String> warnings = new ArrayList<>();

    private Path empty(Path jar) throws Exception {
        return TestJars.jar(jar, Map.of("readme.txt", new byte[0]));
    }

    @Test
    void jarsAreFoundInPisOrderOnceEach() throws Exception {
        Path project = empty(cwd.resolve(".piji/extensions/b.jar"));
        Path projectFirst = empty(cwd.resolve(".piji/extensions/a.jar"));
        Files.writeString(cwd.resolve(".piji/extensions/notes.txt"), "not a jar");
        Path global = empty(agentDir.resolve("extensions/g.jar"));
        Path setting = empty(scratch.resolve("settings/s.jar"));
        Path cli = empty(cwd.resolve("libs/c.jar"));

        List<Path> found = ExtensionJars.find(cwd, agentDir,
                List.of(setting.getParent(), scratch.resolve("missing.jar"), cwd.resolve(".piji/extensions/notes.txt")),
                List.of("libs/c.jar", ".piji/extensions/a.jar"), true, warnings::add);

        assertThat(found).containsExactly(projectFirst.toRealPath(), project.toRealPath(), global.toRealPath(),
                setting.toRealPath(), cli.toRealPath());
        assertThat(warnings).containsExactly("Extension path not found: " + scratch.resolve("missing.jar"),
                "Not an extension jar: " + cwd.resolve(".piji/extensions/notes.txt"));
    }

    @Test
    void withoutDiscoveryOnlyTheCommandLinePathsCount() throws Exception {
        empty(cwd.resolve(".piji/extensions/p.jar"));
        empty(agentDir.resolve("extensions/g.jar"));
        Path cli = empty(cwd.resolve("c.jar"));

        assertThat(ExtensionJars.find(cwd, agentDir, List.of(scratch), List.of("c.jar"), false, warnings::add))
                .containsExactly(cli.toRealPath());
        assertThat(warnings).isEmpty();
    }

    @Test
    void aJarsDeclaredExtensionsLoadAndBrokenJarsAreSkipped() throws Exception {
        Path greeter = TestJars.greeter(scratch, scratch.resolve("greeter.jar"));
        Path none = empty(scratch.resolve("none.jar"));
        Path missingClass = TestJars.jar(scratch.resolve("missing.jar"),
                Map.of(TestJars.SERVICES, "demo.Missing\n".getBytes(StandardCharsets.UTF_8)));

        List<PijiExtension> loaded = ExtensionJars.load(List.of(none, greeter, missingClass), warnings::add);

        assertThat(loaded).extracting(PijiExtension::name).containsExactly("greeter");
        assertThat(warnings).hasSize(2);
        assertThat(warnings.getFirst()).isEqualTo("No extensions found in " + none);
        assertThat(warnings.getLast()).startsWith("Failed to load extension " + missingClass + ": ")
                .contains("demo.Missing");
    }

    @Test
    void aJvmIsNotANativeImage() {
        assertThat(ExtensionJars.inNativeImage()).isFalse();
    }
}
