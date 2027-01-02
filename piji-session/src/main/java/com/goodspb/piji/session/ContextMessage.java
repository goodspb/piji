package com.goodspb.piji.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.session.compaction.ContextTokens;
import java.util.List;

/**
 * An application message that is part of the model's context. It says itself what the model sees, so modules and
 * applications can add their own kinds; {@link SessionMessage} has the ones every session can hold.
 *
 * <p>Compaction treats it like a user message: it starts a turn, and the kept part of the context can begin with it.
 */
public interface ContextMessage extends AppMessage {

    /**
     * Returns what the model sees in place of this message.
     *
     * @return the messages, usually one user message; empty to keep this message from the model
     */
    List<Message> toLlm();

    /**
     * Returns about how many tokens this message takes in the model's context, which decides when the conversation
     * is compacted and how much of it is kept. By default, what {@link #toLlm()} returns is measured.
     *
     * @return the estimated tokens, 0 when the model does not see the message
     */
    default long estimatedTokens() {
        return ContextTokens.sum(toLlm().stream().map(AgentMessage::of).toList());
    }
}
