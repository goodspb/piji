package com.goodspb.piji.agent;

import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ToolResultMessage;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * What happens during a run, in order. The agent prints nothing itself: UIs, output modes and session
 * recording all subscribe to these events.
 *
 * <p>A run emits {@link AgentStart}, then one or more turns, then {@link AgentEnd}. A turn is one assistant
 * response with its tool calls: {@link TurnStart}, the messages added to the transcript, the tool executions,
 * and {@link TurnEnd}.
 */
public sealed interface AgentEvent {

    /** The run started. */
    record AgentStart() implements AgentEvent {}

    /** A turn started: the next request to the model is being prepared. */
    record TurnStart() implements AgentEvent {}

    /**
     * A message is being added to the transcript. Sent for every message: system, user, assistant, tool
     * result and application messages. For an assistant message, the message is the first partial one.
     *
     * @param message the message
     */
    record MessageStart(AgentMessage message) implements AgentEvent {}

    /**
     * The streamed assistant message changed. Sent only while an assistant message streams.
     *
     * @param message the message so far
     * @param assistantEvent the provider event behind the change
     */
    record MessageUpdate(AgentMessage message, AssistantEvent assistantEvent) implements AgentEvent {}

    /**
     * A message was added to the transcript in its final form.
     *
     * @param message the message
     */
    record MessageEnd(AgentMessage message) implements AgentEvent {}

    /**
     * A tool started running.
     *
     * @param toolCallId the id of the tool call
     * @param toolName the tool name
     * @param args the validated arguments
     */
    record ToolExecutionStart(String toolCallId, String toolName, JsonNode args) implements AgentEvent {}

    /**
     * A running tool reported a partial result.
     *
     * @param toolCallId the id of the tool call
     * @param toolName the tool name
     * @param partial the result so far
     */
    record ToolExecutionUpdate(String toolCallId, String toolName, ToolResult partial) implements AgentEvent {}

    /**
     * A tool call finished, ran or not; its result message follows.
     *
     * @param toolCallId the id of the tool call
     * @param toolName the tool name
     * @param result the final result, after {@link AgentOptions#afterToolCall()}
     * @param isError whether the model sees the result as an error
     */
    record ToolExecutionEnd(String toolCallId, String toolName, ToolResult result, boolean isError)
            implements AgentEvent {}

    /**
     * A turn ended.
     *
     * @param message the assistant message of the turn
     * @param toolResults the results of its tool calls, in call order
     */
    record TurnEnd(AssistantMessage message, List<ToolResultMessage> toolResults) implements AgentEvent {

        /**
         * Copies the results into an unmodifiable list.
         *
         * @param message the assistant message
         * @param toolResults the tool results
         */
        public TurnEnd {
            toolResults = List.copyOf(toolResults);
        }
    }

    /**
     * The run ended; the last event of a run.
     *
     * @param newMessages the messages the run added to the transcript
     */
    record AgentEnd(List<AgentMessage> newMessages) implements AgentEvent {

        /**
         * Copies the messages into an unmodifiable list.
         *
         * @param newMessages the added messages
         */
        public AgentEnd {
            newMessages = List.copyOf(newMessages);
        }
    }
}
