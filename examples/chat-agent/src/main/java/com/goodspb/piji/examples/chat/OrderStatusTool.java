package com.goodspb.piji.examples.chat;

import com.goodspb.piji.agent.AgentTool;
import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.schema.Schema;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Looks up an order of the made-up shop. */
final class OrderStatusTool implements AgentTool {

    /** The tool's name. */
    static final String NAME = "order_status";

    /** The tool's only parameter. */
    static final String ORDER = "order";

    private static final Map<String, String> ORDERS = Map.of(
            "1001", "shipped yesterday, arrives in two days",
            "1002", "being packed",
            "1003", "delivered; it can still be returned for 20 days");

    private static final JsonNode PARAMETERS = Schema.object()
            .prop(ORDER, Schema.string().desc("The order number, such as 1001"))
            .required(ORDER)
            .build();

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String label() {
        return "Order status";
    }

    @Override
    public String description() {
        return "Get the status of an order by its number.";
    }

    @Override
    public JsonNode parameters() {
        return PARAMETERS;
    }

    @Override
    public ToolResult execute(String toolCallId, JsonNode args, ToolContext ctx) {
        String order = args.path(ORDER).asString("").strip();
        String status = ORDERS.get(order);
        return status == null ? ToolResult.error("There is no order " + order + ".")
                : ToolResult.text("Order " + order + ": " + status + ".");
    }
}
