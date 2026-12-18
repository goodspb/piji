package com.goodspb.piji.agent;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ToolCall;
import tools.jackson.databind.JsonNode;

/**
 * Decides whether a tool call may run. Called after its arguments passed validation. Must not throw; a hook
 * that throws ends the turn with an error.
 */
@FunctionalInterface
public interface BeforeToolCall {

    /** Lets every call run. */
    BeforeToolCall ALLOW_ALL = call -> Decision.ALLOW;

    /**
     * Decides about one tool call.
     *
     * @param call the call and what surrounds it
     * @return {@link Decision#ALLOW} or a {@link Decision.Block}
     */
    Decision decide(Call call);

    /**
     * A tool call about to run.
     *
     * @param assistantMessage the message that asked for the call
     * @param toolCall the call as the model sent it
     * @param args the validated arguments
     * @param context the transcript and tools at this point
     */
    record Call(AssistantMessage assistantMessage, ToolCall toolCall, JsonNode args, AgentContext context) {}

    /** The outcome of {@link #decide(Call)}. */
    sealed interface Decision {

        /** Run the tool. */
        Decision ALLOW = new Allow();

        /** Run the tool. */
        record Allow() implements Decision {}

        /**
         * Do not run the tool; the model gets an error result with the reason.
         *
         * @param reason why the call was blocked, for the model
         */
        record Block(String reason) implements Decision {}
    }
}
