package com.goodspb.piji.examples.chat;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.session.compaction.CompactionDetails;
import com.goodspb.piji.session.compaction.CompactionPrompts;
import java.util.List;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * How a long chat is summarized. The default prompts suit an agent working on a task, so the chat brings its own,
 * and the orders that were looked up are listed by code rather than left to the model.
 */
final class ChatSummary {

    private static final String FORMAT = """
            Write short bullet points under these headings:

            ## Customer
            [What the customer told about themselves and how they want to be helped]

            ## Requests
            [What they asked for, and how each request ended or what is still open]

            ## Promises
            [What the assistant said would happen, or "(none)"]""";

    /** What the model is asked. */
    static final CompactionPrompts PROMPTS = new CompactionPrompts(
            "You summarize support chats for the assistant that continues them. Do not answer the customer.",
            "Summarize the chat above. " + FORMAT,
            "Update the summary in <previous-summary> with the chat above. Keep what is still true. " + FORMAT,
            "The chat above is the start of one long exchange whose end is kept. Say in a few sentences what the "
                    + "customer asked and what was done so far.");

    /** Lists every order the assistant looked up, including those from earlier summaries. */
    static final CompactionDetails ORDERS = ChatSummary::orders;

    private ChatSummary() {}

    private static CompactionDetails.Collected orders(List<AgentMessage> messages, @Nullable JsonNode previous) {
        var orders = new TreeSet<String>();
        if (previous != null) {
            previous.path("orders").forEach(order -> orders.add(order.asString()));
        }
        for (AgentMessage message : messages) {
            if (message instanceof LlmMessage(AssistantMessage assistant)) {
                for (ToolCall call : assistant.toolCalls()) {
                    String order = call.arguments().path(OrderStatusTool.ORDER).asString("");
                    if (call.name().equals(OrderStatusTool.NAME) && !order.isBlank()) {
                        orders.add(order.strip());
                    }
                }
            }
        }
        if (orders.isEmpty()) {
            return new CompactionDetails.Collected("", null);
        }
        var data = JsonNodeFactory.instance.objectNode();
        orders.forEach(data.putArray("orders")::add);
        return new CompactionDetails.Collected("\n\n## Orders looked up\n" + String.join(", ", orders), data);
    }
}
