package com.goodspb.piji.examples.http;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Turns agent events into the few events a chat page needs: {@code text_delta}, {@code thinking_delta},
 * {@code tool_start}, {@code tool_end}, then {@code error} if the run failed and always {@code done}. Everything
 * else the agent reports is left out.
 */
final class EventMapper {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private EventMapper() {}

    /**
     * Maps one agent event.
     *
     * @param event the event
     * @return the events to send, often none
     */
    static List<SseEvent> map(AgentEvent event) {
        return switch (event) {
            case AgentEvent.MessageUpdate update -> delta(update.assistantEvent());
            case AgentEvent.ToolExecutionStart start -> {
                ObjectNode data = NODES.objectNode().put("id", start.toolCallId()).put("name", start.toolName());
                data.set("args", start.args());
                yield List.of(new SseEvent("tool_start", data));
            }
            case AgentEvent.ToolExecutionEnd end -> List.of(new SseEvent("tool_end", NODES.objectNode()
                    .put("id", end.toolCallId()).put("name", end.toolName()).put("isError", end.isError())
                    .put("text", end.result().text())));
            case AgentEvent.AgentEnd end -> finish(end.newMessages());
            case AgentEvent.AgentStart start -> List.of();
            case AgentEvent.TurnStart start -> List.of();
            case AgentEvent.MessageStart start -> List.of();
            case AgentEvent.MessageEnd messageEnd -> List.of();
            case AgentEvent.ToolExecutionUpdate update -> List.of();
            case AgentEvent.TurnEnd turnEnd -> List.of();
        };
    }

    private static List<SseEvent> delta(AssistantEvent event) {
        return switch (event) {
            case AssistantEvent.TextDelta text ->
                    List.of(new SseEvent("text_delta", NODES.objectNode().put("delta", text.delta())));
            case AssistantEvent.ThinkingDelta thinking ->
                    List.of(new SseEvent("thinking_delta", NODES.objectNode().put("delta", thinking.delta())));
            default -> List.of();
        };
    }

    /** The run's outcome: the last reply's stop reason, and the usage of all its replies. */
    private static List<SseEvent> finish(List<AgentMessage> messages) {
        List<AssistantMessage> replies = messages.stream()
                .filter(message -> message instanceof LlmMessage(AssistantMessage reply))
                .map(message -> (AssistantMessage) ((LlmMessage) message).message())
                .toList();
        StopReason reason = replies.isEmpty() ? StopReason.STOP : replies.getLast().stopReason();
        ObjectNode done = NODES.objectNode().put("stopReason", reason.name().toLowerCase(Locale.ROOT));
        done.set("usage", usage(replies));
        String error = replies.isEmpty() ? null : replies.getLast().errorMessage();
        if (reason == StopReason.ERROR && error != null) {
            return List.of(new SseEvent("error", NODES.objectNode().put("message", error)),
                    new SseEvent("done", done));
        }
        return List.of(new SseEvent("done", done));
    }

    private static ObjectNode usage(List<AssistantMessage> replies) {
        long input = 0;
        long output = 0;
        double cost = 0;
        for (AssistantMessage reply : replies) {
            Usage usage = reply.usage();
            input += usage.input() + usage.cacheRead() + usage.cacheWrite();
            output += usage.output();
            cost += usage.cost().total();
        }
        return NODES.objectNode().put("inputTokens", input).put("outputTokens", output).put("cost", cost);
    }
}
