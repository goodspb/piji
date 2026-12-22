package com.goodspb.piji.examples.extension;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.schema.Schema;
import com.goodspb.piji.coding.CodingTool;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** The {@code todo} tool: add an item, mark one done, or list them. */
final class TodoTool implements CodingTool {

    private static final JsonNode PARAMETERS = Schema.object()
            .prop("action", Schema.enumOf("add", "done", "list").desc("What to do"))
            .prop("text", Schema.string().desc("The item to add (for add)"))
            .prop("id", Schema.integer().desc("The item to mark done (for done)"))
            .required("action")
            .build();

    private final TodoList todos;

    TodoTool(TodoList todos) {
        this.todos = todos;
    }

    @Override
    public String name() {
        return "todo";
    }

    @Override
    public String label() {
        return "todo";
    }

    @Override
    public String description() {
        return "Keep a todo list for the current task: add an item, mark one done by id, or list them all.";
    }

    @Override
    public JsonNode parameters() {
        return PARAMETERS;
    }

    @Override
    public String snippet() {
        return "Keep a todo list for multi-step tasks";
    }

    @Override
    public List<String> guidelines() {
        return List.of("For tasks with several steps, add each step with todo first and mark it done when finished.");
    }

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
        return switch (args.path("action").asString()) {
            case "add" -> {
                String text = args.path("text").asString("").strip();
                if (text.isEmpty()) {
                    yield ToolResult.error("add needs a non-empty text");
                }
                TodoList.Item item = todos.add(text);
                yield ToolResult.text("Added " + item.id() + ". " + item.text() + "\n\n" + todos.render());
            }
            case "done" -> todos.complete(args.path("id").asInt(0))
                    ? ToolResult.text(todos.render())
                    : ToolResult.error("No todo with id " + args.path("id").asString() + "\n\n" + todos.render());
            default -> ToolResult.text(todos.render());
        };
    }
}
