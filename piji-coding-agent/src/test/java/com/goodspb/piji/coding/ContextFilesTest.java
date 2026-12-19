package com.goodspb.piji.coding;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.coding.SystemPrompt.ContextFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ContextFilesTest {

    @TempDir
    Path root;

    private final List<String> warnings = new ArrayList<>();

    private Path write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    /** Only files under the test directory: real ancestors of the temporary directory are not ours to check. */
    private List<ContextFile> load(Path cwd, Path agentDir) throws Exception {
        Path realRoot = root.toRealPath();
        return ContextFiles.load(cwd, agentDir, warnings::add).stream()
                .filter(f -> Path.of(f.path()).startsWith(root) || Path.of(f.path()).startsWith(realRoot))
                .toList();
    }

    @Test
    void globalFileComesFirstThenAncestorsFromTheRootDown() throws Exception {
        Path agentDir = root.resolve("home/.piji");
        write(agentDir.resolve("AGENTS.md"), "global");
        write(root.resolve("repo/AGENTS.md"), "\uFEFFrepo");
        write(root.resolve("repo/sub/CLAUDE.md"), "sub");
        Path cwd = root.resolve("repo/sub/deeper");
        Files.createDirectories(cwd);

        List<ContextFile> files = load(cwd, agentDir);

        assertThat(files).extracting(ContextFile::content).containsExactly("global", "repo", "sub");
        assertThat(files.get(1).path()).isEqualTo(root.resolve("repo/AGENTS.md").toString());
        assertThat(warnings).isEmpty();
    }

    @Test
    void eachDirectoryContributesItsPreferredFileOnly() throws Exception {
        Path cwd = root.resolve("repo");
        write(cwd.resolve("CLAUDE.md"), "claude");
        write(cwd.resolve("AGENTS.md"), "agents");
        write(cwd.resolve("AGENTS.override.md"), "override");

        assertThat(load(cwd, root.resolve("none"))).extracting(ContextFile::content).containsExactly("override");
    }

    @Test
    void aFileReachedTwiceIsLoadedOnce() throws Exception {
        Path agentDir = root.resolve("repo");
        write(agentDir.resolve("AGENTS.md"), "shared");
        Path cwd = root.resolve("repo/linked");
        Files.createDirectories(cwd);
        Files.createSymbolicLink(cwd.resolve("AGENTS.md"), agentDir.resolve("AGENTS.md"));

        assertThat(load(cwd, agentDir)).extracting(ContextFile::content).containsExactly("shared");
    }

    @Test
    void directoriesNamedLikeContextFilesAreSkipped() throws Exception {
        Path cwd = root.resolve("repo");
        Files.createDirectories(cwd.resolve("AGENTS.md"));
        write(cwd.resolve("CLAUDE.md"), "claude");

        assertThat(load(cwd, root.resolve("none"))).extracting(ContextFile::content).containsExactly("claude");
    }
}
