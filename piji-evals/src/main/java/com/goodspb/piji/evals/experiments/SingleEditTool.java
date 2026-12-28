package com.goodspb.piji.evals.experiments;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.coding.tools.EditTool;
import java.io.IOException;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code edit} of piji 0.2: one replacement per call. The real {@link EditTool} does the work, so only the shape
 * of the arguments and what the model is told about it differ.
 */
final class SingleEditTool implements CodingTool {

    private static final JsonNode PARAMETERS = Schema.object()
            .prop("path", Schema.string().desc("Path to the file to edit (relative or absolute)"))
            .prop("oldText", Schema.string().desc("Exact text to replace. It must be unique in the file."))
            .prop("newText", Schema.string().desc("Replacement text."))
            .required("path", "oldText", "newText")
            .build();

    private final EditTool edit = new EditTool();

    @Override
    public String name() {
        return edit.name();
    }

    @Override
    public String label() {
        return edit.label();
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
        ObjectNode list = JsonNodeFactory.instance.objectNode();
        list.set("path", args.get("path"));
        list.putArray("edits").addObject().put("oldText", args.get("oldText").asString())
                .put("newText", args.get("newText").asString());
        return edit.execute(toolCallId, list, ctx);
    }
}
