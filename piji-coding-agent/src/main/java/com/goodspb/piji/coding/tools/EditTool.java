package com.goodspb.piji.coding.tools;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.internal.LineDiff;
import com.goodspb.piji.coding.internal.TextEdit;
import com.goodspb.piji.coding.internal.ToolPaths;
import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Replaces one exact, unique piece of text in a file, a port of Pi's {@code edit} tool with a single edit per
 * call. Line endings (LF, CRLF) and a byte order mark are kept. The result's details hold a display diff, a
 * unified patch and the first changed line.
 */
public final class EditTool implements CodingTool {

    private static final String BOM = "\uFEFF";

    private static final JsonNode PARAMETERS = Schema.object()
            .prop("path", Schema.string().desc("Path to the file to edit (relative or absolute)"))
            .prop("oldText", Schema.string().desc("Exact text to replace. It must be unique in the file."))
            .prop("newText", Schema.string().desc("Replacement text."))
            .required("path", "oldText", "newText")
            .build();

    /** Creates the tool. */
    public EditTool() {}

    @Override
    public String name() {
        return "edit";
    }

    @Override
    public String label() {
        return "edit";
    }

    @Override
    public String description() {
        return "Edit a single file using exact text replacement. oldText must match a unique region of the file,"
                + " including all whitespace and newlines. Do not include large unchanged regions just to make"
                + " the match unique.";
    }

    @Override
    public JsonNode parameters() {
        return PARAMETERS;
    }

    @Override
    public String snippet() {
        return "Make precise file edits with exact text replacement";
    }

    @Override
    public List<String> guidelines() {
        return List.of(
                "Use edit for targeted changes.",
                "oldText must exactly and uniquely match the file. Keep matches short; include only enough"
                        + " surrounding text to make them unique.");
    }

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws IOException {
        String path = args.get("path").asString();
        Path file = ToolPaths.resolve(path, ctx.cwd());
        if (!Files.isRegularFile(file)) {
            String reason = Files.isDirectory(file) ? "It is a directory." : "File not found.";
            return ToolResult.error("Could not edit file: " + path + ". " + reason);
        }
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (MalformedInputException e) {
            // Writing back replacement characters would corrupt the file.
            return ToolResult.error("Could not edit file: " + path + ". It is not valid UTF-8 text.");
        }
        // The model never includes an invisible byte order mark in oldText.
        String bom = raw.startsWith(BOM) ? BOM : "";
        String content = raw.substring(bom.length());
        String normalized = TextEdit.normalizeToLf(content);
        TextEdit.Replacement replacement;
        try {
            replacement = TextEdit.find(normalized, args.get("oldText").asString(), args.get("newText").asString(), path);
        } catch (TextEdit.EditException e) {
            return ToolResult.error(e.getMessage());
        }
        String edited = replacement.applyTo(normalized);
        // Diff before writing, so a diff failure cannot follow a write.
        LineDiff diff = LineDiff.of(path, normalized, edited);
        if (ctx.cancel().isCancelled()) {
            return ToolResult.error("Operation aborted");
        }
        String result = content.equals(normalized) ? edited : TextEdit.applyToOriginal(content, replacement);
        Files.writeString(file, bom + result, StandardCharsets.UTF_8);
        return ToolResult.text("Successfully replaced 1 block(s) in " + path + ".").withDetails(details(diff));
    }

    private static ObjectNode details(LineDiff diff) {
        ObjectNode node = JsonNodeFactory.instance.objectNode().put("diff", diff.diff()).put("patch", diff.patch());
        if (diff.firstChangedLine() != null) {
            node.put("firstChangedLine", diff.firstChangedLine().intValue());
        }
        return node;
    }
}
