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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Replaces exact, unique pieces of text in a file, a port of Pi's {@code edit} tool. A call holds one or more edits,
 * all matched against the original file; either all are applied or none. Line endings (LF, CRLF) and a byte order
 * mark are kept. The result's details hold a display diff, a unified patch and the first changed line.
 */
public final class EditTool implements CodingTool {

    private static final String BOM = "\uFEFF";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final JsonNode PARAMETERS = Schema.object()
            .prop("path", Schema.string().desc("Path to the file to edit (relative or absolute)"))
            .prop("edits", Schema.array(Schema.object()
                    .prop("oldText", Schema.string().desc("Exact text to replace. It must be unique in the original"
                            + " file and must not overlap with any other edits[].oldText in the same call."))
                    .prop("newText", Schema.string().desc("Replacement text."))
                    .required("oldText", "newText"))
                    .desc("One or more replacements. Each is matched against the original file, not incrementally."
                            + " If two changes touch the same block or nearby lines, merge them into one."))
            .required("path", "edits")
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
        return "Edit a single file using exact text replacement. Every edits[].oldText must match a unique,"
                + " non-overlapping region of the original file, including all whitespace and newlines. If two changes"
                + " affect the same block or nearby lines, merge them into one edit. Do not include large unchanged"
                + " regions just to connect distant changes.";
    }

    @Override
    public JsonNode parameters() {
        return PARAMETERS;
    }

    @Override
    public String snippet() {
        return "Make precise file edits with exact text replacement, including multiple disjoint edits in one call";
    }

    @Override
    public List<String> guidelines() {
        return List.of(
                "Use edit for targeted changes. Batch changes to one file in a single call.",
                "Each edits[].oldText must exactly and uniquely match the original file. Keep matches short and"
                        + " non-overlapping; include only enough surrounding text to make them unique.");
    }

    /**
     * Accepts what some models send instead of the list of edits: the list as a JSON string, a single edit, or
     * {@code oldText} and {@code newText} next to {@code path}.
     */
    @Override
    public JsonNode prepareArguments(JsonNode args) {
        if (!(args instanceof ObjectNode object)) {
            return args;
        }
        JsonNode edits = parseIfText(object.path("edits"));
        boolean topLevel = isEdit(object);
        if (!edits.isArray() && !isEdit(edits) && !topLevel) {
            return args;
        }
        ArrayNode all = JsonNodeFactory.instance.arrayNode();
        if (edits.isArray()) {
            edits.forEach(all::add);
        } else if (isEdit(edits)) {
            all.add(edits);
        }
        ObjectNode prepared = object.deepCopy();
        if (topLevel) {
            all.addObject().put("oldText", object.get("oldText").asString())
                    .put("newText", object.get("newText").asString());
            prepared.remove(List.of("oldText", "newText"));
        }
        prepared.set("edits", all);
        return prepared;
    }

    private static boolean isEdit(JsonNode node) {
        return node.path("oldText").isString() && node.path("newText").isString();
    }

    private static JsonNode parseIfText(JsonNode edits) {
        if (!edits.isString()) {
            return edits;
        }
        try {
            return MAPPER.readTree(edits.asString());
        } catch (JacksonException e) {
            // Left as it is, so that the check of the arguments reports it.
            return edits;
        }
    }

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws IOException {
        String path = args.get("path").asString();
        List<TextEdit.Edit> edits = args.get("edits").valueStream()
                .map(edit -> new TextEdit.Edit(edit.get("oldText").asString(), edit.get("newText").asString()))
                .toList();
        if (edits.isEmpty()) {
            return ToolResult.error("edits must contain at least one replacement.");
        }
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
        List<TextEdit.Replacement> replacements;
        try {
            replacements = TextEdit.find(normalized, edits, path);
        } catch (TextEdit.EditException e) {
            return ToolResult.error(e.getMessage());
        }
        String edited = TextEdit.apply(normalized, replacements);
        // Diff before writing, so a diff failure cannot follow a write.
        LineDiff diff = LineDiff.of(path, normalized, edited);
        if (ctx.cancel().isCancelled()) {
            return ToolResult.error("Operation aborted");
        }
        String result = content.equals(normalized) ? edited : TextEdit.applyToOriginal(content, replacements);
        Files.writeString(file, bom + result, StandardCharsets.UTF_8);
        return ToolResult.text("Successfully replaced " + edits.size() + " block(s) in " + path + ".")
                .withDetails(details(diff));
    }

    private static ObjectNode details(LineDiff diff) {
        ObjectNode node = JsonNodeFactory.instance.objectNode().put("diff", diff.diff()).put("patch", diff.patch());
        if (diff.firstChangedLine() != null) {
            node.put("firstChangedLine", diff.firstChangedLine().intValue());
        }
        return node;
    }
}
