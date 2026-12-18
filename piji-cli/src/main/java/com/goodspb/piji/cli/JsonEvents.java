package com.goodspb.piji.cli;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Content;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Turns agent events into the JSON lines of {@code --mode json}, in Pi's wire format: a snake_case
 * {@code type}, camelCase fields, timestamps in epoch milliseconds. Like Pi's {@code toJsonEvent},
 * {@code message_update} leaves out the growing message and carries only the delta and the usage.
 */
final class JsonEvents {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private JsonEvents() {}

    /**
     * Encodes one event.
     *
     * @param event the event
     * @return the JSON object
     */
    static ObjectNode encode(AgentEvent event) {
        return switch (event) {
            case AgentEvent.AgentStart start -> typed("agent_start");
            case AgentEvent.TurnStart start -> typed("turn_start");
            case AgentEvent.MessageStart(AgentMessage message) -> typed("message_start").set("message", message(message));
            case AgentEvent.MessageUpdate update -> messageUpdate(update);
            case AgentEvent.MessageEnd(AgentMessage message) -> typed("message_end").set("message", message(message));
            case AgentEvent.ToolExecutionStart(String id, String name, var args) -> typed("tool_execution_start")
                    .put("toolCallId", id).put("toolName", name).set("args", args);
            case AgentEvent.ToolExecutionUpdate(String id, String name, ToolResult partial) ->
                    typed("tool_execution_update").put("toolCallId", id).put("toolName", name)
                            .set("partialResult", toolResult(partial));
            case AgentEvent.ToolExecutionEnd(String id, String name, ToolResult result, boolean isError) ->
                    typed("tool_execution_end").put("toolCallId", id).put("toolName", name)
                            .<ObjectNode>set("result", toolResult(result)).put("isError", isError);
            case AgentEvent.TurnEnd(AssistantMessage message, List<ToolResultMessage> results) -> {
                var node = typed("turn_end").set("message", assistant(message));
                ArrayNode array = node.putArray("toolResults");
                results.forEach(result -> array.add(toolResultMessage(result)));
                yield node;
            }
            case AgentEvent.AgentEnd(List<AgentMessage> messages) -> {
                var node = typed("agent_end");
                ArrayNode array = node.putArray("messages");
                messages.forEach(message -> array.add(message(message)));
                yield node;
            }
        };
    }

    private static ObjectNode messageUpdate(AgentEvent.MessageUpdate update) {
        var node = typed("message_update");
        AssistantMessage partial = partialOf(update.assistantEvent());
        node.set("usage", usage(partial.usage()));
        node.set("assistantMessageEvent", assistantEvent(update.assistantEvent()));
        return node;
    }

    private static AssistantMessage partialOf(AssistantEvent event) {
        return switch (event) {
            case AssistantEvent.Start e -> e.partial();
            case AssistantEvent.TextStart e -> e.partial();
            case AssistantEvent.TextDelta e -> e.partial();
            case AssistantEvent.TextEnd e -> e.partial();
            case AssistantEvent.ThinkingStart e -> e.partial();
            case AssistantEvent.ThinkingDelta e -> e.partial();
            case AssistantEvent.ThinkingEnd e -> e.partial();
            case AssistantEvent.ToolCallStart e -> e.partial();
            case AssistantEvent.ToolCallDelta e -> e.partial();
            case AssistantEvent.ToolCallEnd e -> e.partial();
            case AssistantEvent.Done e -> e.message();
            case AssistantEvent.Error e -> e.message();
        };
    }

    /** Encodes a streaming event without its partial message. */
    static ObjectNode assistantEvent(AssistantEvent event) {
        return switch (event) {
            case AssistantEvent.Start e -> typed("start");
            case AssistantEvent.TextStart e -> indexed("text_start", e.index());
            case AssistantEvent.TextDelta e -> indexed("text_delta", e.index()).put("delta", e.delta());
            case AssistantEvent.TextEnd e -> indexed("text_end", e.index()).put("content", e.text());
            case AssistantEvent.ThinkingStart e -> indexed("thinking_start", e.index());
            case AssistantEvent.ThinkingDelta e -> indexed("thinking_delta", e.index()).put("delta", e.delta());
            case AssistantEvent.ThinkingEnd e ->
                    indexed("thinking_end", e.index()).put("content", e.thinking().thinking());
            case AssistantEvent.ToolCallStart e -> {
                var node = indexed("toolcall_start", e.index());
                if (e.partial().content().get(e.index()) instanceof ToolCall call) {
                    node.put("id", call.id()).put("toolName", call.name());
                }
                yield node;
            }
            case AssistantEvent.ToolCallDelta e -> indexed("toolcall_delta", e.index()).put("delta", e.delta());
            case AssistantEvent.ToolCallEnd e -> indexed("toolcall_end", e.index()).set("toolCall", content(e.call()));
            case AssistantEvent.Done e -> typed("done").put("reason", stopReason(e.reason()))
                    .set("message", assistant(e.message()));
            case AssistantEvent.Error e -> typed("error").put("reason", stopReason(e.reason()))
                    .set("error", assistant(e.message()));
        };
    }

    /** Encodes a transcript message. */
    static ObjectNode message(AgentMessage message) {
        return switch (message) {
            case LlmMessage(Message llm) -> switch (llm) {
                case SystemMessage system -> system(system);
                case UserMessage user -> user(user);
                case AssistantMessage assistant -> assistant(assistant);
                case ToolResultMessage result -> toolResultMessage(result);
            };
            case AppMessage app -> NODES.objectNode().put("role", app.kind());
        };
    }

    private static ObjectNode system(SystemMessage message) {
        var node = NODES.objectNode().put("role", "system").put("content", message.content());
        ObjectNode sections = node.putObject("sections");
        message.sections().forEach((name, text) -> {
            if (text == null) {
                sections.putNull(name);
            } else {
                sections.put(name, text);
            }
        });
        ArrayNode added = node.putArray("toolsAdded");
        for (Tool tool : message.toolsAdded()) {
            added.addObject().put("name", tool.name()).put("description", tool.description())
                    .set("parameters", tool.parameters());
        }
        ArrayNode removed = node.putArray("toolsRemoved");
        message.toolsRemoved().forEach(name -> removed.addObject().put("name", name));
        return timestamp(node, message.timestamp());
    }

    private static ObjectNode user(UserMessage message) {
        var node = NODES.objectNode().put("role", "user");
        node.set("content", contents(message.content()));
        return timestamp(node, message.timestamp());
    }

    private static ObjectNode assistant(AssistantMessage message) {
        var node = NODES.objectNode().put("role", "assistant");
        node.set("content", contents(message.content()));
        node.put("api", message.api().id()).put("provider", message.provider()).put("model", message.model());
        node.set("usage", usage(message.usage()));
        node.put("stopReason", stopReason(message.stopReason()));
        if (message.errorMessage() != null) {
            node.put("errorMessage", message.errorMessage());
        }
        return timestamp(node, message.timestamp());
    }

    private static ObjectNode toolResultMessage(ToolResultMessage message) {
        var node = NODES.objectNode().put("role", "toolResult")
                .put("toolCallId", message.toolCallId()).put("toolName", message.toolName());
        node.set("content", contents(message.content()));
        if (message.details() != null) {
            node.set("details", message.details());
        }
        node.put("isError", message.isError());
        return timestamp(node, message.timestamp());
    }

    private static ObjectNode toolResult(ToolResult result) {
        var node = NODES.objectNode();
        node.set("content", contents(result.content()));
        node.set("details", result.details() == null ? NODES.nullNode() : result.details());
        return node;
    }

    private static ArrayNode contents(List<? extends Content> blocks) {
        ArrayNode array = NODES.arrayNode();
        blocks.forEach(block -> array.add(content(block)));
        return array;
    }

    private static ObjectNode content(Content block) {
        return switch (block) {
            case TextContent text -> NODES.objectNode().put("type", "text").put("text", text.text());
            case ImageContent image -> NODES.objectNode().put("type", "image").put("data", image.data())
                    .put("mimeType", image.mimeType());
            case ThinkingContent thinking -> thinking(thinking);
            case ToolCall call -> toolCall(call);
        };
    }

    private static ObjectNode thinking(ThinkingContent thinking) {
        var node = NODES.objectNode().put("type", "thinking").put("thinking", thinking.thinking());
        if (thinking.signature() != null) {
            node.put("thinkingSignature", thinking.signature());
        }
        if (thinking.redacted()) {
            node.put("redacted", true);
        }
        return node;
    }

    private static ObjectNode toolCall(ToolCall call) {
        var node = NODES.objectNode().put("type", "toolCall").put("id", call.id()).put("name", call.name());
        node.set("arguments", call.arguments());
        if (call.argumentsError() != null) {
            node.put("argumentsError", call.argumentsError());
        }
        return node;
    }

    private static ObjectNode usage(Usage usage) {
        var node = NODES.objectNode().put("input", usage.input()).put("output", usage.output())
                .put("cacheRead", usage.cacheRead()).put("cacheWrite", usage.cacheWrite())
                .put("totalTokens", usage.totalTokens());
        node.putObject("cost").put("input", usage.cost().input()).put("output", usage.cost().output())
                .put("cacheRead", usage.cost().cacheRead()).put("cacheWrite", usage.cost().cacheWrite())
                .put("total", usage.cost().total());
        return node;
    }

    /** Pi's stop reason names. */
    static String stopReason(StopReason reason) {
        return switch (reason) {
            case STOP -> "stop";
            case LENGTH -> "length";
            case TOOL_USE -> "toolUse";
            case ERROR -> "error";
            case ABORTED -> "aborted";
        };
    }

    private static ObjectNode typed(String type) {
        return NODES.objectNode().put("type", type);
    }

    private static ObjectNode indexed(String type, int index) {
        return typed(type).put("contentIndex", index);
    }

    private static ObjectNode timestamp(ObjectNode node, @Nullable Instant timestamp) {
        return node.put("timestamp", timestamp == null ? 0 : timestamp.toEpochMilli());
    }
}
