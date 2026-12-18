package com.goodspb.piji.agent;

import java.util.List;

/**
 * The transcript and tools of a run at one point in time.
 *
 * @param messages the transcript
 * @param tools the tools that can run
 */
public record AgentContext(List<AgentMessage> messages, List<AgentTool> tools) {

    /**
     * Copies both lists into unmodifiable lists.
     *
     * @param messages the transcript
     * @param tools the tools
     */
    public AgentContext {
        messages = List.copyOf(messages);
        tools = List.copyOf(tools);
    }
}
