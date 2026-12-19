package com.goodspb.piji.agent;

import java.util.List;

/**
 * Messages that were waiting in the agent's queues.
 *
 * @param steering the steering messages, oldest first
 * @param followUps the follow-up messages, oldest first
 */
public record QueuedMessages(List<AgentMessage> steering, List<AgentMessage> followUps) {

    /**
     * Copies the lists into unmodifiable ones.
     *
     * @param steering the steering messages
     * @param followUps the follow-up messages
     */
    public QueuedMessages {
        steering = List.copyOf(steering);
        followUps = List.copyOf(followUps);
    }

    /**
     * Returns whether no message was queued.
     *
     * @return {@code true} if both lists are empty
     */
    public boolean isEmpty() {
        return steering.isEmpty() && followUps.isEmpty();
    }
}
