package com.goodspb.piji.examples.http;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import java.util.List;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Encodes a conversation for {@code GET /sessions/{id}}: user, assistant and tool messages, as plain text. */
final class TranscriptJson {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private TranscriptJson() {}

    /**
     * Encodes the messages; system messages and app messages are left out.
     *
     * @param messages the agent's messages
     * @return {@code {"messages": [...]}}
     */
    static ObjectNode encode(List<AgentMessage> messages) {
        ObjectNode root = NODES.objectNode();
        ArrayNode array = root.putArray("messages");
        for (AgentMessage message : messages) {
            if (message instanceof LlmMessage(Message wrapped)) {
                encode(wrapped, array);
            }
        }
        return root;
    }

    private static void encode(Message message, ArrayNode array) {
        switch (message) {
            case UserMessage user -> array.addObject().put("role", "user").put("text", text(user.content()));
            case AssistantMessage reply -> {
                ObjectNode node = array.addObject().put("role", "assistant").put("text", reply.text());
                ArrayNode calls = node.putArray("toolCalls");
                for (ToolCall call : reply.toolCalls()) {
                    calls.addObject().put("id", call.id()).put("name", call.name()).set("args", call.arguments());
                }
            }
            case ToolResultMessage result -> array.addObject().put("role", "toolResult")
                    .put("toolName", result.toolName()).put("text", text(result.content()))
                    .put("isError", result.isError());
            case SystemMessage system -> { }
        }
    }

    private static String text(List<UserContent> content) {
        var text = new StringBuilder();
        for (UserContent block : content) {
            if (block instanceof TextContent part) {
                text.append(part.text());
            }
        }
        return text.toString();
    }
}
