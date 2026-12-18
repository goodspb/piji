package com.goodspb.piji.coding.tools;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.internal.FileSniffer;
import com.goodspb.piji.coding.internal.LineWindow;
import com.goodspb.piji.coding.internal.ToolPaths;
import com.goodspb.piji.coding.internal.Truncation;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reads a text file or an image, a port of Pi's {@code read} tool. Text is truncated to
 * {@value Truncation#MAX_LINES} lines or 50 KB, with a note on how to continue; images are attached as they
 * are, without resizing. Binary files are refused.
 */
public final class ReadTool implements CodingTool {

    /** The largest image attached, so its base64 form stays within 5 MB. */
    static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024 * 3 / 4;

    private static final JsonNode PARAMETERS = Schema.object()
            .prop("path", Schema.string().desc("Path to the file to read (relative or absolute)"))
            .prop("offset", Schema.integer().desc("Line number to start reading from (1-indexed)"))
            .prop("limit", Schema.integer().desc("Maximum number of lines to read"))
            .required("path")
            .build();

    /** Creates the tool. */
    public ReadTool() {}

    @Override
    public String name() {
        return "read";
    }

    @Override
    public String label() {
        return "read";
    }

    @Override
    public String description() {
        return "Read the contents of a file. Supports text files and images (jpg, png, gif, webp). Images are sent"
                + " as attachments. For text files, output is truncated to " + Truncation.MAX_LINES + " lines or "
                + Truncation.MAX_BYTES / 1024 + "KB (whichever is hit first). Use offset/limit for large files."
                + " When you need the full file, continue with offset until complete.";
    }

    @Override
    public JsonNode parameters() {
        return PARAMETERS;
    }

    @Override
    public String snippet() {
        return "Read file contents";
    }

    @Override
    public List<String> guidelines() {
        return List.of("Use read to examine files instead of cat or sed.");
    }

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws IOException {
        String path = args.get("path").asString();
        Integer offset = optionalInt(args, "offset");
        Integer limit = optionalInt(args, "limit");
        if (limit != null && limit < 0) {
            return ToolResult.error("limit must not be negative");
        }
        Path file = ToolPaths.resolve(path, ctx.cwd());
        if (!Files.exists(file)) {
            return ToolResult.error("File not found: " + path);
        }
        if (Files.isDirectory(file)) {
            return ToolResult.error("Path is a directory, not a file: " + path);
        }
        FileSniffer.Kind kind = FileSniffer.sniff(file);
        if (kind.imageMimeType() != null) {
            return readImage(file, kind.imageMimeType());
        }
        if (kind.binary()) {
            return ToolResult.error("Cannot read binary file: " + path);
        }
        return readText(file, path, offset, limit, ctx);
    }

    private static ToolResult readImage(Path file, String mimeType) throws IOException {
        long size = Files.size(file);
        String note = "Read image file [" + mimeType + "]";
        if (size > MAX_IMAGE_BYTES) {
            return ToolResult.text(note + "\nImage is " + Truncation.formatSize(size) + ", larger than the "
                    + Truncation.formatSize(MAX_IMAGE_BYTES) + " limit for attachments; it was not attached.");
        }
        String data = Base64.getEncoder().encodeToString(Files.readAllBytes(file));
        return new ToolResult(List.of(new TextContent(note), new ImageContent(mimeType, data)), null, false);
    }

    private static ToolResult readText(
            Path file, String path, @Nullable Integer offset, @Nullable Integer limit, ToolContext ctx)
            throws IOException {
        int startLine = offset == null ? 0 : Math.max(0, offset - 1);
        int startDisplay = startLine + 1;
        LineWindow window = LineWindow.read(file, startLine, limit, ctx.cancel());
        int totalLines = window.totalFileLines();
        if (startLine >= totalLines) {
            return ToolResult.error("Offset " + offset + " is beyond end of file (" + totalLines + " lines total)");
        }
        Truncation truncation = window.truncation();
        if (truncation.firstLineExceedsLimit()) {
            String text = "[Line " + startDisplay + " is " + Truncation.formatSize(window.firstLineBytes())
                    + ", exceeds " + Truncation.formatSize(Truncation.MAX_BYTES) + " limit. Use bash: sed -n '"
                    + startDisplay + "p' " + path + " | head -c " + Truncation.MAX_BYTES + "]";
            return ToolResult.text(text).withDetails(details(truncation));
        }
        if (truncation.truncated()) {
            int endDisplay = startDisplay + truncation.outputLines() - 1;
            String limitNote = "bytes".equals(truncation.truncatedBy())
                    ? " (" + Truncation.formatSize(Truncation.MAX_BYTES) + " limit)"
                    : "";
            String text = truncation.content() + "\n\n[Showing lines " + startDisplay + "-" + endDisplay + " of "
                    + totalLines + limitNote + ". Use offset=" + (endDisplay + 1) + " to continue.]";
            return ToolResult.text(text).withDetails(details(truncation));
        }
        if (limit != null && startLine + limit < totalLines) {
            int remaining = totalLines - (startLine + limit);
            return ToolResult.text(truncation.content() + "\n\n[" + remaining + " more lines in file. Use offset="
                    + (startLine + limit + 1) + " to continue.]");
        }
        return ToolResult.text(truncation.content());
    }

    private static ObjectNode details(Truncation truncation) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        node.putObject("truncation")
                .put("truncatedBy", truncation.truncatedBy())
                .put("totalLines", truncation.totalLines())
                .put("totalBytes", truncation.totalBytes())
                .put("outputLines", truncation.outputLines())
                .put("outputBytes", truncation.outputBytes());
        return node;
    }

    private static @Nullable Integer optionalInt(JsonNode args, String name) {
        JsonNode value = args.get(name);
        return value == null || value.isNull() ? null : value.asInt();
    }
}
