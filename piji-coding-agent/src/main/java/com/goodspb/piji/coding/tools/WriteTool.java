package com.goodspb.piji.coding.tools;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.internal.ToolPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** Creates or overwrites a file, creating parent directories, a port of Pi's {@code write} tool. */
public final class WriteTool implements CodingTool {

    private static final JsonNode PARAMETERS = Schema.object()
            .prop("path", Schema.string().desc("Path to the file to write (relative or absolute)"))
            .prop("content", Schema.string().desc("Content to write to the file"))
            .required("path", "content")
            .build();

    /** Creates the tool. */
    public WriteTool() {}

    @Override
    public String name() {
        return "write";
    }

    @Override
    public String label() {
        return "write";
    }

    @Override
    public String description() {
        return "Write content to a file. Creates the file if it doesn't exist, overwrites if it does."
                + " Automatically creates parent directories.";
    }

    @Override
    public JsonNode parameters() {
        return PARAMETERS;
    }

    @Override
    public String snippet() {
        return "Create or overwrite files";
    }

    @Override
    public List<String> guidelines() {
        return List.of("Use write only for new files or complete rewrites.");
    }

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws IOException {
        String path = args.get("path").asString();
        byte[] content = args.get("content").asString().getBytes(StandardCharsets.UTF_8);
        Path file = ToolPaths.resolve(path, ctx.cwd());
        if (Files.isDirectory(file)) {
            return ToolResult.error("Path is a directory, not a file: " + path);
        }
        if (ctx.cancel().isCancelled()) {
            return ToolResult.error("Operation aborted");
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(file, content);
        return ToolResult.text("Successfully wrote to " + path);
    }
}
