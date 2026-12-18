package com.goodspb.piji.agent;

import com.goodspb.piji.ai.Message;

/**
 * A transcript entry the model sees: a system, user, assistant or tool result message.
 *
 * @param message the message
 */
public record LlmMessage(Message message) implements AgentMessage {}
