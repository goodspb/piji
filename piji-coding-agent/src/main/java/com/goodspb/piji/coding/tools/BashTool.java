package com.goodspb.piji.coding.tools;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.internal.OutputAccumulator;
import com.goodspb.piji.coding.internal.ShellRun;
import com.goodspb.piji.coding.internal.Truncation;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs a shell command in the working directory, a port of Pi's {@code bash} tool. Output (stdout and stderr
 * merged) streams to {@link ToolContext#update}; the result keeps the last {@value Truncation#MAX_LINES}
 * lines or 50 KB, and when output was cut, all of it is saved to a temporary file named in the result. A
 * non-zero exit code makes the result an error. Timeout and cancellation kill the whole process tree.
 */
public final class BashTool implements CodingTool {

    /** The default shell. */
    public static final Path DEFAULT_SHELL = Path.of("/bin/bash");

    /** The longest allowed timeout, as Pi: what a 32-bit millisecond timer holds. */
    static final double MAX_TIMEOUT_SECONDS = Integer.MAX_VALUE / 1000.0;

    /** The least time between two progress updates, as Pi. */
    static final long UPDATE_INTERVAL_MS = 100;

    private static final JsonNode PARAMETERS = Schema.object()
            .prop("command", Schema.string().desc("Shell command to execute"))
            .prop("timeout", Schema.number().desc("Timeout in seconds (optional, no default timeout)"))
            .required("command")
            .build();

    private final Path shell;

    /** Creates the tool with {@link #DEFAULT_SHELL}. */
    public BashTool() {
        this(DEFAULT_SHELL);
    }

    /**
     * Creates the tool with another bash-compatible shell, run as {@code shell -c command}.
     *
     * @param shell the shell
     */
    public BashTool(Path shell) {
        this.shell = shell;
    }

    @Override
    public String name() {
        return "bash";
    }

    @Override
    public String label() {
        return "bash";
    }

    @Override
    public String description() {
        return "Execute a bash command in the current working directory. Returns stdout and stderr. Output is"
                + " truncated to last " + Truncation.MAX_LINES + " lines or " + Truncation.MAX_BYTES / 1024
                + "KB (whichever is hit first). If truncated, full output is saved to a temp file. Optionally"
                + " provide a timeout in seconds.";
    }

    @Override
    public JsonNode parameters() {
        return PARAMETERS;
    }

    @Override
    public String snippet() {
        return "Execute bash commands (ls, grep, find, etc.)";
    }

    @Override
    public List<String> guidelines() {
        return List.of();
    }

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx)
            throws IOException, InterruptedException {
        String command = args.get("command").asString();
        JsonNode timeoutNode = args.get("timeout");
        Double timeout = timeoutNode == null || timeoutNode.isNull() ? null : timeoutNode.asDouble();
        if (timeout != null && (!Double.isFinite(timeout) || timeout <= 0)) {
            return ToolResult.error("Invalid timeout: must be a finite number of seconds");
        }
        if (timeout != null && timeout > MAX_TIMEOUT_SECONDS) {
            return ToolResult.error("Invalid timeout: maximum is " + seconds(MAX_TIMEOUT_SECONDS) + " seconds");
        }
        if (!Files.isDirectory(ctx.cwd())) {
            return ToolResult.error("Working directory does not exist: " + ctx.cwd() + "\nCannot execute bash commands.");
        }
        var output = new OutputAccumulator("piji-bash");
        var lastUpdate = new AtomicLong();
        ctx.update(new ToolResult(List.of(), null, false));
        ShellRun.Outcome outcome = ShellRun.run(shell, command, ctx.cwd(),
                timeout == null ? null : Math.round(timeout * 1000), ctx.cancel(), (data, length) -> {
                    output.append(data, length);
                    long now = System.nanoTime();
                    long last = lastUpdate.get();
                    if (now - last >= UPDATE_INTERVAL_MS * 1_000_000 && lastUpdate.compareAndSet(last, now)) {
                        ctx.update(progress(output.snapshot()));
                    }
                });
        output.finish();
        OutputAccumulator.Snapshot snapshot = output.snapshot();
        ctx.update(progress(snapshot));
        return switch (outcome) {
            case ShellRun.Outcome.Aborted aborted -> ToolResult.error(withStatus(format(snapshot, ""), "Command aborted"));
            case ShellRun.Outcome.TimedOut timedOut -> ToolResult.error(withStatus(format(snapshot, ""),
                    "Command timed out after " + seconds(timeout == null ? 0 : timeout) + " seconds"));
            case ShellRun.Outcome.Exited exited -> {
                String text = format(snapshot, "(no output)");
                ToolResult result = exited.exitCode() == 0
                        ? ToolResult.text(text)
                        : ToolResult.error(withStatus(text, "Command exited with code " + exited.exitCode()));
                yield result.withDetails(details(snapshot));
            }
        };
    }

    private static ToolResult progress(OutputAccumulator.Snapshot snapshot) {
        return new ToolResult(List.of(new TextContent(snapshot.content())), details(snapshot), false);
    }

    /** The output with a note on what was cut and where the rest is, as Pi's {@code formatOutput}. */
    private static String format(OutputAccumulator.Snapshot snapshot, String emptyText) {
        Truncation truncation = snapshot.truncation();
        String text = snapshot.content().isEmpty() ? emptyText : snapshot.content();
        if (!truncation.truncated()) {
            return text;
        }
        String fullOutput = snapshot.fullOutputError() != null
                ? "Could not save the full output: " + snapshot.fullOutputError()
                : "Full output: " + snapshot.fullOutputPath();
        long startLine = truncation.totalLines() - truncation.outputLines() + 1;
        long endLine = truncation.totalLines();
        if (truncation.lastLinePartial()) {
            return text + "\n\n[Showing last " + Truncation.formatSize(truncation.outputBytes()) + " of line "
                    + startLine + " (line is " + Truncation.formatSize(snapshot.lastLineBytes()) + "). " + fullOutput + "]";
        }
        String limit = "lines".equals(truncation.truncatedBy())
                ? ""
                : " (" + Truncation.formatSize(Truncation.MAX_BYTES) + " limit)";
        return text + "\n\n[Showing lines " + startLine + "-" + endLine + " of " + truncation.totalLines() + limit
                + ". " + fullOutput + "]";
    }

    private static String withStatus(String text, String status) {
        return text.isEmpty() ? status : text + "\n\n" + status;
    }

    private static @Nullable ObjectNode details(OutputAccumulator.Snapshot snapshot) {
        Truncation truncation = snapshot.truncation();
        if (!truncation.truncated()) {
            return null;
        }
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.putObject("truncation")
                .put("truncatedBy", truncation.truncatedBy())
                .put("totalLines", truncation.totalLines())
                .put("totalBytes", truncation.totalBytes())
                .put("outputLines", truncation.outputLines())
                .put("outputBytes", truncation.outputBytes());
        if (snapshot.fullOutputPath() != null) {
            node.put("fullOutputPath", snapshot.fullOutputPath().toString());
        }
        if (snapshot.fullOutputError() != null) {
            node.put("fullOutputError", snapshot.fullOutputError());
        }
        return node;
    }

    /** Formats seconds as JavaScript prints numbers: no fraction when there is none. */
    private static String seconds(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }
}
