package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.session.CompactionEvent;
import com.goodspb.piji.session.MessageJson;
import com.goodspb.piji.session.compaction.CompactionResult;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Encodes agent events as JSON objects in Pi's wire format: a snake_case {@code type}, camelCase fields,
 * timestamps in epoch milliseconds. The CLI writes them in {@code --mode json} and RPC mode, and process
 * extensions receive them. Like Pi's {@code toJsonEvent}, {@code message_update} leaves out the growing message
 * and carries only the delta and the usage.
 */
public final class AgentEventJson {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private AgentEventJson() {}

    /**
     * Encodes one event.
     *
     * @param event the event
     * @return the JSON object
     */
    public static ObjectNode encode(AgentEvent event) {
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
                results.forEach(result -> array.add(MessageJson.encode(result)));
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

    /**
     * Encodes a compaction event as Pi's {@code compaction_start} or {@code compaction_end}; as in Pi's JSON, a
     * missing result or error message is left out.
     *
     * @param event the event
     * @return the JSON object
     */
    public static ObjectNode encode(CompactionEvent event) {
        String reason = event.reason().name().toLowerCase(Locale.ROOT);
        return switch (event) {
            case CompactionEvent.Start start -> typed("compaction_start").put("reason", reason);
            case CompactionEvent.End end -> {
                var node = typed("compaction_end").put("reason", reason);
                if (end.result() != null) {
                    node.set("result", compactionResult(end.result()));
                }
                node.put("aborted", end.aborted()).put("willRetry", end.willRetry());
                if (end.errorMessage() != null) {
                    node.put("errorMessage", end.errorMessage());
                }
                yield node;
            }
        };
    }

    /**
     * Encodes a compaction result as Pi's {@code CompactionResult}, with the summary's usage added.
     *
     * @param result the compaction result
     * @return the JSON object
     */
    public static ObjectNode compactionResult(CompactionResult result) {
        var node = NODES.objectNode().put("summary", result.summary())
                .put("firstKeptEntryId", result.firstKeptEntryId()).put("tokensBefore", result.tokensBefore());
        node.set("usage", usage(result.usage()));
        if (result.details() != null) {
            node.set("details", result.details());
        }
        return node;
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
    private static ObjectNode assistantEvent(AssistantEvent event) {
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
            case AssistantEvent.ToolCallEnd e ->
                    indexed("toolcall_end", e.index()).set("toolCall", MessageJson.content(e.call()));
            case AssistantEvent.Done e -> typed("done").put("reason", stopReason(e.reason()))
                    .set("message", assistant(e.message()));
            case AssistantEvent.Error e -> typed("error").put("reason", stopReason(e.reason()))
                    .set("error", assistant(e.message()));
        };
    }

    private static ObjectNode message(AgentMessage message) {
        return CodingMessageJson.encode(message);
    }

    private static ObjectNode assistant(AssistantMessage message) {
        return MessageJson.encode(message);
    }

    /**
     * Encodes a tool result as {@code {content, details}}, the shape of {@code tool_execution_end}'s
     * {@code result}.
     *
     * @param result the tool result
     * @return the JSON object
     */
    public static ObjectNode toolResult(ToolResult result) {
        var node = NODES.objectNode();
        node.set("content", MessageJson.contents(result.content()));
        node.set("details", result.details() == null ? NODES.nullNode() : result.details());
        return node;
    }

    private static ObjectNode usage(Usage usage) {
        return MessageJson.usage(usage);
    }

    private static String stopReason(StopReason reason) {
        return MessageJson.stopReason(reason);
    }

    private static ObjectNode typed(String type) {
        return NODES.objectNode().put("type", type);
    }

    private static ObjectNode indexed(String type, int index) {
        return typed(type).put("contentIndex", index);
    }
}
