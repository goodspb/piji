package com.goodspb.piji.coding.tools;

import static com.goodspb.piji.coding.tools.TestContext.text;
import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.CodingTools;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class WriteToolTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private ToolResult write(TestContext ctx, String path, String content) throws IOException {
        return new WriteTool().execute("call-1", JSON.createObjectNode().put("path", path).put("content", content), ctx);
    }

    @Test
    void createsParentDirectories() throws IOException {
        ToolResult result = write(new TestContext(dir), "a/b/hello.txt", "héllo");

        assertThat(text(result)).isEqualTo("Successfully wrote to a/b/hello.txt");
        assertThat(Files.readString(dir.resolve("a/b/hello.txt"))).isEqualTo("héllo");
    }

    @Test
    void overwritesExistingFiles() throws IOException {
        Files.writeString(dir.resolve("f.txt"), "a much longer old content");

        write(new TestContext(dir), "f.txt", "new");

        assertThat(Files.readString(dir.resolve("f.txt"))).isEqualTo("new");
    }

    @Test
    void refusesDirectoriesAndCancelledRuns() throws IOException {
        Files.createDirectory(dir.resolve("sub"));
        var cancelled = new TestContext(dir);
        cancelled.cancel().cancel();

        assertThat(write(new TestContext(dir), "sub", "x").isError()).isTrue();
        ToolResult aborted = write(cancelled, "never.txt", "x");
        assertThat(text(aborted)).isEqualTo("Operation aborted");
        assertThat(dir.resolve("never.txt")).doesNotExist();
    }

    @Test
    void defaultsListTheToolsWithPromptText() {
        assertThat(CodingTools.defaults()).extracting(CodingTool::name).containsExactly("read", "write", "edit");
        assertThat(CodingTools.defaults()).allSatisfy(tool -> {
            assertThat(tool.snippet()).isNotBlank();
            assertThat(tool.guidelines()).isNotEmpty();
        });
    }
}
