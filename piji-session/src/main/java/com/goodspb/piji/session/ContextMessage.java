package com.goodspb.piji.session;

import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.ai.Message;
import java.util.List;

/**
 * An application message that is part of the model's context. It says itself what the model sees, so modules and
 * applications can add their own kinds; {@link SessionMessage} has the ones every session can hold.
 */
public interface ContextMessage extends AppMessage {

    /**
     * Returns what the model sees in place of this message.
     *
     * @return the messages, usually one user message; empty to keep this message from the model
     */
    List<Message> toLlm();
}
