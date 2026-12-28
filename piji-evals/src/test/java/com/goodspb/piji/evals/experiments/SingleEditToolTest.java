package com.goodspb.piji.evals.experiments;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.CancellationToken;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class SingleEditToolTest {

    @TempDir
    Path dir;

    @Test
    void replacesOneText() throws IOException {
        Path file = Files.writeString(dir.resolve("f.txt"), "one\ntwo\n");
        var args = JsonMapper.builder().build().createObjectNode()
                .put("path", "f.txt").put("oldText", "two").put("newText", "2");
        var tool = new SingleEditTool();

        ToolResult result = tool.execute("call-1", args, new ToolContext() {
            @Override
            public CancellationToken cancel() {
                return CancellationToken.none();
            }

            @Override
            public void update(ToolResult partial) {}

            @Override
            public Path cwd() {
                return dir;
            }
        });

        assertThat(result.isError()).isFalse();
        assertThat(file).hasContent("one\n2\n");
        assertThat(tool.parameters().path("properties").has("edits")).isFalse();
    }
}
