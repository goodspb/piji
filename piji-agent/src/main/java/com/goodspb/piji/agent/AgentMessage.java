package com.goodspb.piji.agent;

import com.goodspb.piji.ai.Message;
import java.util.ArrayList;
import java.util.List;

/**
 * An entry of the agent's transcript: either a message for the model or a message of the application.
 */
public sealed interface AgentMessage permits LlmMessage, AppMessage {

    /**
     * Wraps a model message.
     *
     * @param message the message
     * @return the transcript entry
     */
    static AgentMessage of(Message message) {
        return new LlmMessage(message);
    }

    /**
     * The default conversion for requests: keeps the model messages and drops application messages.
     *
     * @param messages the transcript
     * @return the messages the model sees
     */
    static List<Message> llmMessages(List<? extends AgentMessage> messages) {
        var result = new ArrayList<Message>(messages.size());
        for (AgentMessage message : messages) {
            if (message instanceof LlmMessage(Message wrapped)) {
                result.add(wrapped);
            }
        }
        return List.copyOf(result);
    }
}
