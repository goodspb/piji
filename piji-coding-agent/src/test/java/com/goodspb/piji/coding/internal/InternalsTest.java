package com.goodspb.piji.coding.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.ai.CancellationToken;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InternalsTest {

    @TempDir
    Path dir;

    @Test
    void resolvesPathsLikePi() {
        Path cwd = Path.of("/work/project");
        Path home = Path.of(System.getProperty("user.home"));

        assertThat(ToolPaths.resolve("src/../a.txt", cwd)).isEqualTo(Path.of("/work/project/a.txt"));
        assertThat(ToolPaths.resolve("/etc/hosts", cwd)).isEqualTo(Path.of("/etc/hosts"));
        assertThat(ToolPaths.resolve("~", cwd)).isEqualTo(home);
        assertThat(ToolPaths.resolve("~/notes.md", cwd)).isEqualTo(home.resolve("notes.md"));
        assertThat(ToolPaths.resolve("file:///tmp/x%20y.txt", cwd)).isEqualTo(Path.of("/tmp/x y.txt"));
        assertThatThrownBy(() -> ToolPaths.resolve("", cwd)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void headTruncationCountsLinesAndBytes() {
        assertThat(Truncation.head("a\nb\n")).satisfies(t -> {
            assertThat(t.truncated()).isFalse();
            assertThat(t.totalLines()).isEqualTo(2);
        });
        assertThat(Truncation.formatSize(512)).isEqualTo("512B");
        assertThat(Truncation.formatSize(1536)).isEqualTo("1.5KB");
        assertThat(Truncation.formatSize(3 * 1024 * 1024)).isEqualTo("3.0MB");
        assertThat(Truncation.utf8Length("aé€😀")).isEqualTo(1 + 2 + 3 + 4);
    }

    /** The streaming window must decide exactly as truncating the selected text in memory, as Pi's does. */
    @Test
    void lineWindowMatchesInMemoryTruncation() throws IOException {
        var random = new Random(42);
        List<String> samples = List.of("", "\n", "a", "a\n", "a\nb", "a\n\n", "é\n".repeat(3000),
                ("z".repeat(70_000) + "\n").repeat(2), "short\n" + "w".repeat(60_000));
        for (int round = 0; round < 30; round++) {
            var text = new StringBuilder();
            int lines = random.nextInt(3000);
            for (int i = 0; i < lines; i++) {
                text.append("x".repeat(random.nextInt(random.nextBoolean() ? 10 : 200))).append('\n');
            }
            check(text.toString(), random.nextInt(5), random.nextBoolean() ? null : random.nextInt(2500));
        }
        for (String sample : samples) {
            check(sample, 0, null);
            check(sample, 1, 1);
        }
    }

    private void check(String text, int startLine, Integer limit) throws IOException {
        Path file = Files.writeString(dir.resolve("sample.txt"), text);
        LineWindow window = LineWindow.read(file, startLine, limit, CancellationToken.none());

        String[] all = text.split("\n", -1);
        int end = limit == null ? all.length : Math.min(startLine + limit, all.length);
        String selected = startLine >= all.length ? "" : String.join("\n", List.of(all).subList(startLine, end));
        Truncation expected = Truncation.head(selected);

        assertThat(window.totalFileLines()).isEqualTo(all.length);
        if (startLine < all.length) {
            assertThat(window.truncation()).as("start %d limit %s", startLine, limit).isEqualTo(expected);
        }
    }
}
