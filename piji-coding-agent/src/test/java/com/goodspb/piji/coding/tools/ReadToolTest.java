package com.goodspb.piji.coding.tools;

import static com.goodspb.piji.coding.tools.TestContext.text;
import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.ImageContent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class ReadToolTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private final ReadTool tool = new ReadTool();

    private ToolResult read(String path) throws IOException {
        return read(JSON.createObjectNode().put("path", path));
    }

    private ToolResult read(ObjectNode args) throws IOException {
        return tool.execute("call-1", args, new TestContext(dir));
    }

    private Path write(String name, String content) throws IOException {
        return Files.writeString(dir.resolve(name), content);
    }

    private static String lines(int count, String prefix) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> prefix + i).collect(Collectors.joining("\n"));
    }

    @Test
    void readsATextFileAsItIs() throws IOException {
        write("a.txt", "one\r\ntwo\n");

        ToolResult result = read("a.txt");

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).isEqualTo("one\r\ntwo\n");
        assertThat(result.details()).isNull();
    }

    @Test
    void offsetAndLimitSelectLinesAndSayWhatIsLeft() throws IOException {
        write("a.txt", lines(10, "line "));

        ToolResult result = read(JSON.createObjectNode().put("path", "a.txt").put("offset", 3).put("limit", 2));

        assertThat(text(result)).isEqualTo("line 3\nline 4\n\n[6 more lines in file. Use offset=5 to continue.]");
        assertThat(text(read(JSON.createObjectNode().put("path", "a.txt").put("offset", 9)))).isEqualTo(
                "line 9\nline 10");
    }

    @Test
    void longFilesAreCutAtTheLineLimit() throws IOException {
        write("big.txt", lines(2500, ""));

        ToolResult result = read("big.txt");

        assertThat(text(result)).startsWith("1\n2\n").endsWith(
                "\n2000\n\n[Showing lines 1-2000 of 2500. Use offset=2001 to continue.]");
        assertThat(result.details().get("truncation").get("truncatedBy").asString()).isEqualTo("lines");
    }

    @Test
    void wideFilesAreCutAtTheByteLimit() throws IOException {
        write("wide.txt", lines(100, "x".repeat(999)));

        String text = text(read("wide.txt"));

        assertThat(text).contains("(50.0KB limit). Use offset=");
        assertThat(text.substring(0, text.indexOf("\n\n[")).getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(50 * 1024);
    }

    @Test
    void aFirstLineOverTheLimitPointsToBash() throws IOException {
        write("one-line.json", "y".repeat(60 * 1024));

        assertThat(text(read("one-line.json"))).isEqualTo(
                "[Line 1 is 60.0KB, exceeds 50.0KB limit. Use bash: sed -n '1p' one-line.json | head -c 51200]");
    }

    @Test
    void reportsBadPathsAndOffsets() throws IOException {
        write("a.txt", "one\ntwo");
        Files.write(dir.resolve("blob.bin"), new byte[] {1, 2, 0, 3});

        ToolResult beyond = read(JSON.createObjectNode().put("path", "a.txt").put("offset", 5));
        assertThat(beyond.isError()).isTrue();
        assertThat(text(beyond)).isEqualTo("Offset 5 is beyond end of file (2 lines total)");
        assertThat(text(read("missing.txt"))).isEqualTo("File not found: missing.txt");
        assertThat(text(read("."))).startsWith("Path is a directory");
        assertThat(text(read("blob.bin"))).isEqualTo("Cannot read binary file: blob.bin");
    }

    @Test
    void attachesImages() throws IOException {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 0};
        Files.write(dir.resolve("pic.png"), png);

        ToolResult result = read(dir.resolve("pic.png").toString());

        assertThat(text(result)).isEqualTo("Read image file [image/png]");
        var image = (ImageContent) result.content().get(1);
        assertThat(image.mimeType()).isEqualTo("image/png");
        assertThat(Base64.getDecoder().decode(image.data())).isEqualTo(png);
    }

    @Test
    void decodesInvalidUtf8WithReplacementCharacters() throws IOException {
        Files.write(dir.resolve("latin1.txt"), new byte[] {'c', 'a', 'f', (byte) 0xe9});

        assertThat(text(read("latin1.txt"))).isEqualTo("caf\uFFFD");
    }

    @Test
    void emptyFilesReadAsEmpty() throws IOException {
        write("empty.txt", "");

        ToolResult result = read("empty.txt");

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).isEmpty();
    }
}
