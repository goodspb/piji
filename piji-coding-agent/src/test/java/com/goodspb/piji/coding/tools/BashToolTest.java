package com.goodspb.piji.coding.tools;

import static com.goodspb.piji.coding.tools.TestContext.text;
import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.coding.internal.OutputAccumulator;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Timeout(20)
class BashToolTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private ToolResult bash(TestContext ctx, ObjectNode args) throws Exception {
        return new BashTool().execute("call-1", args, ctx);
    }

    private ToolResult bash(String command) throws Exception {
        return bash(new TestContext(dir), JSON.createObjectNode().put("command", command));
    }

    private ToolResult bash(String command, double timeout) throws Exception {
        return bash(new TestContext(dir), JSON.createObjectNode().put("command", command).put("timeout", timeout));
    }

    @Test
    void runsInTheWorkingDirectoryWithStderrMerged() throws Exception {
        ToolResult result = bash("pwd; echo oops 1>&2");

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).isEqualTo(dir.toRealPath() + "\noops\n");
        assertThat(result.details()).isNull();
    }

    @Test
    void nonZeroExitCodesAreErrors() throws Exception {
        ToolResult failed = bash("echo partial; exit 3");

        assertThat(failed.isError()).isTrue();
        assertThat(text(failed)).isEqualTo("partial\n\n\nCommand exited with code 3");
        assertThat(text(bash("true"))).isEqualTo("(no output)");
        assertThat(text(bash("exit 1"))).isEqualTo("(no output)\n\nCommand exited with code 1");
    }

    @Test
    void timeoutKillsTheWholeProcessTree() throws Exception {
        Path pidFile = dir.resolve("pid");
        long started = System.nanoTime();

        ToolResult result = bash("sleep 30 & echo $! > pid; echo started; wait", 0.5);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        assertThat(result.isError()).isTrue();
        assertThat(text(result)).isEqualTo("started\n\n\nCommand timed out after 0.5 seconds");
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        Thread.sleep(200);
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    @Test
    void abortStopsTheCommand() throws Exception {
        var ctx = new TestContext(dir);
        var run = CompletableFuture.supplyAsync(() -> {
            try {
                return bash(ctx, JSON.createObjectNode().put("command", "echo begin; sleep 30"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        while (ctx.updates().stream().noneMatch(update -> !update.content().isEmpty() && text(update).contains("begin"))) {
            Thread.sleep(20);
        }

        ctx.cancel().cancel();
        ToolResult result = run.get();

        assertThat(result.isError()).isTrue();
        assertThat(text(result)).isEqualTo("begin\n\n\nCommand aborted");
    }

    @Test
    void aBackgroundProcessHoldingThePipeDoesNotHang() throws Exception {
        long started = System.nanoTime();

        ToolResult result = bash("sleep 5 & echo done");

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
        assertThat(text(result)).isEqualTo("done\n");
    }

    @Test
    void longOutputKeepsTheTailAndSavesEverything() throws Exception {
        ToolResult result = bash("seq 1 3000");

        String text = text(result);
        assertThat(text).startsWith("1001\n").contains("\n3000\n\n[Showing lines 1001-3000 of 3000. Full output: ");
        Path full = Path.of(result.details().get("fullOutputPath").asString());
        assertThat(Files.readAllLines(full)).hasSize(3000).startsWith("1", "2");
        assertThat(result.details().get("truncation").get("truncatedBy").asString()).isEqualTo("lines");
        Files.delete(full);
    }

    @Test
    void aHugeSingleLineKeepsItsEnd() throws Exception {
        ToolResult result = bash("head -c 60000 /dev/zero | tr '\\0' 'a'");

        assertThat(text(result)).endsWith("[Showing last 50.0KB of line 1 (line is 58.6KB). Full output: "
                + result.details().get("fullOutputPath").asString() + "]");
        Files.delete(Path.of(result.details().get("fullOutputPath").asString()));
    }

    @Test
    void streamsProgressUpdates() throws Exception {
        var ctx = new TestContext(dir);

        bash(ctx, JSON.createObjectNode().put("command", "echo one; sleep 0.3; echo two"));

        assertThat(ctx.updates().getFirst().content()).isEmpty();
        assertThat(text(ctx.updates().getLast())).isEqualTo("one\ntwo\n");
        assertThat(ctx.updates()).anyMatch(update -> !update.content().isEmpty() && text(update).equals("one\n"));
    }

    @Test
    void rejectsBadTimeouts() throws Exception {
        assertThat(text(bash("true", -1))).isEqualTo("Invalid timeout: must be a finite number of seconds");
        assertThat(text(bash("true", 3_000_000))).isEqualTo("Invalid timeout: maximum is 2147483.647 seconds");
    }

    @Test
    void accumulatorDecodesCharactersSplitAcrossChunks() {
        var output = new OutputAccumulator("test");
        byte[] bytes = "h€llo\n".getBytes(StandardCharsets.UTF_8);

        output.append(bytes, 2);
        output.append(new byte[] {bytes[2], bytes[3]}, 2);
        output.append(java.util.Arrays.copyOfRange(bytes, 4, bytes.length), bytes.length - 4);
        output.finish();

        assertThat(output.snapshot().content()).isEqualTo("h€llo\n");
        assertThat(output.snapshot().truncation().totalBytes()).isEqualTo(bytes.length);
    }
}
