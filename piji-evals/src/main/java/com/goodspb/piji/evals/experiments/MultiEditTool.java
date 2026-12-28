package com.goodspb.piji.evals.experiments;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.ai.schema.SchemaValidator;
import com.goodspb.piji.ai.schema.ValidationError;
import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.tools.EditTool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * An {@code edit} that takes a list of replacements, all matched against the original file; either all are applied or
 * none. The real {@link EditTool} does the matching, so only the shape of the arguments differs from it.
 */
final class MultiEditTool implements CodingTool {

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

    private final EditTool single = new EditTool();

    @Override
    public String name() {
        return single.name();
    }

    @Override
    public String label() {
        return single.label();
    }

    @Override
    public String description() {
        return "Edit a single file using exact text replacement. Every edits[].oldText must match a unique,"
                + " non-overlapping region of the original file, including all whitespace and newlines. If two changes"
                + " affect the same block or nearby lines, merge them into one edit. Do not include large unchanged"
                + " regions just to connect distant changes.";
    }

    /** What the model sees. */
    @Override
    public Tool definition() {
        return new Tool(name(), description(), PARAMETERS);
    }

    /** Accepts any object: {@link #execute} repairs the arguments first and then checks them itself. */
    @Override
    public JsonNode parameters() {
        return Schema.object().build();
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

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) throws IOException {
        var validation = SchemaValidator.parse(PARAMETERS, repair(args));
        if (!validation.ok()) {
            return ToolResult.error("Validation failed for tool \"edit\":\n" + validation.errors().stream()
                    .map(ValidationError::toString).collect(Collectors.joining("\n  - ", "  - ", ""))
                    + "\n\nReceived arguments:\n" + args.toPrettyString());
        }
        String path = validation.value().path("path").asString();
        var edits = new ArrayList<Edit>();
        for (JsonNode edit : validation.value().path("edits")) {
            edits.add(new Edit(edit.path("oldText").asString(), edit.path("newText").asString()));
        }
        if (edits.isEmpty()) {
            return ToolResult.error("edits must contain at least one replacement.");
        }
        return edits.size() == 1 ? single.execute(toolCallId, edits.getFirst().toArgs(path), ctx)
                : editAll(toolCallId, path, edits, ctx);
    }

    private record Edit(String oldText, String newText) {

        ObjectNode toArgs(String path) {
            return JsonNodeFactory.instance.objectNode().put("path", path).put("oldText", oldText)
                    .put("newText", newText);
        }
    }

    /** A range of the original file and what to put there. */
    private record Change(int number, int start, int end, String newText) {}

    private ToolResult editAll(String toolCallId, String path, List<Edit> edits, ToolContext ctx) throws IOException {
        Path file = ctx.cwd().resolve(path);
        if (!Files.isRegularFile(file)) {
            return ToolResult.error("Could not edit file: " + path + ". File not found.");
        }
        String original = Files.readString(file);
        var changes = new ArrayList<Change>();
        // Each edit is tried alone on a copy of the original.
        Path copy = Files.createTempFile("piji-multi-edit-", ".tmp");
        try {
            for (int i = 0; i < edits.size(); i++) {
                Files.writeString(copy, original);
                ToolResult result = single.execute(toolCallId, edits.get(i).toArgs(copy.toString()), ctx);
                if (result.isError()) {
                    return ToolResult.error("edits[" + i + "]: " + text(result).replace(copy.toString(), path)
                            + " None of the edits were applied.");
                }
                changes.add(change(i, original, Files.readString(copy), edits.get(i)));
            }
        } finally {
            Files.deleteIfExists(copy);
        }
        changes.sort(Comparator.comparingInt(Change::start));
        var edited = new StringBuilder();
        int position = 0;
        int previous = -1;
        for (Change change : changes) {
            if (change.start() < position) {
                return ToolResult.error("edits[" + previous + "] and edits[" + change.number() + "] overlap in " + path
                        + ". Merge them into one edit. None of the edits were applied.");
            }
            edited.append(original, position, change.start()).append(change.newText());
            position = change.end();
            previous = change.number();
        }
        Files.writeString(file, edited.append(original.substring(position)));
        return ToolResult.text("Successfully replaced " + edits.size() + " block(s) in " + path + ".");
    }

    /** Where an edit changed the original. */
    private static Change change(int number, String original, String edited, Edit edit) {
        int exact = original.indexOf(edit.oldText());
        if (exact >= 0 && original.indexOf('\r') < 0 && edit.newText().indexOf('\r') < 0) {
            return new Change(number, exact, exact + edit.oldText().length(), edit.newText());
        }
        // A fuzzy match or other line endings: whatever differs.
        int shorter = Math.min(original.length(), edited.length());
        int prefix = 0;
        while (prefix < shorter && original.charAt(prefix) == edited.charAt(prefix)) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < shorter - prefix
                && original.charAt(original.length() - 1 - suffix) == edited.charAt(edited.length() - 1 - suffix)) {
            suffix++;
        }
        return new Change(number, prefix, original.length() - suffix,
                edited.substring(prefix, edited.length() - suffix));
    }

    private static String text(ToolResult result) {
        return result.content().stream()
                .map(content -> content instanceof TextContent text ? text.text() : "")
                .collect(Collectors.joining());
    }

    /**
     * Accepts what some models send instead of the array: the array as a JSON string, a single object, or the
     * replacement at the top level.
     */
    private static JsonNode repair(JsonNode args) {
        if (!(args instanceof ObjectNode object)) {
            return args;
        }
        ObjectNode repaired = object.deepCopy();
        JsonNode edits = parseIfText(repaired.path("edits"));
        if (edits.isObject()) {
            edits = JsonNodeFactory.instance.arrayNode().add(edits);
        }
        if (repaired.has("oldText") && repaired.has("newText")) {
            ArrayNode all = edits.isArray() ? (ArrayNode) edits : JsonNodeFactory.instance.arrayNode();
            ObjectNode edit = all.addObject();
            edit.set("oldText", repaired.remove("oldText"));
            edit.set("newText", repaired.remove("newText"));
            edits = all;
        }
        if (edits.isArray()) {
            repaired.set("edits", edits);
        }
        return repaired;
    }

    private static JsonNode parseIfText(JsonNode edits) {
        if (!edits.isString()) {
            return edits;
        }
        try {
            return MAPPER.readTree(edits.asString());
        } catch (JacksonException e) {
            // Left as it is, so that the check reports it.
            return edits;
        }
    }
}
