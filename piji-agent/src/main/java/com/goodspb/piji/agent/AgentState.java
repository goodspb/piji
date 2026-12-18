package com.goodspb.piji.agent;

import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Transcripts;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * An immutable snapshot of an {@code Agent}.
 *
 * @param model the model for the next request
 * @param thinking the thinking level for the next request
 * @param tools the tools that can run
 * @param messages the transcript
 * @param isStreaming whether a run is in progress
 * @param streamingMessage the assistant message streaming right now, if any
 * @param pendingToolCalls the ids of the tool calls running right now
 * @param errorMessage the error of the most recent failed or aborted turn, if any
 */
public record AgentState(
        Model model,
        ThinkingLevel thinking,
        List<AgentTool> tools,
        List<AgentMessage> messages,
        boolean isStreaming,
        @Nullable AgentMessage streamingMessage,
        Set<String> pendingToolCalls,
        @Nullable String errorMessage) {

    /**
     * Copies the collections into unmodifiable ones.
     *
     * @param model the model
     * @param thinking the thinking level
     * @param tools the tools
     * @param messages the transcript
     * @param isStreaming whether a run is in progress
     * @param streamingMessage the streaming message, or {@code null}
     * @param pendingToolCalls the running tool call ids
     * @param errorMessage the last error, or {@code null}
     */
    public AgentState {
        tools = List.copyOf(tools);
        messages = List.copyOf(messages);
        pendingToolCalls = Set.copyOf(pendingToolCalls);
    }

    /**
     * Returns the system prompt in effect, replayed from the system messages of the transcript. To change it,
     * add a system message.
     *
     * @return the prompt, empty when there is none
     */
    public String systemPrompt() {
        return Transcripts.currentSystemMessage(AgentMessage.llmMessages(messages))
                .map(Transcripts::systemText)
                .orElse("");
    }
}
