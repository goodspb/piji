package com.goodspb.piji.agent;

import java.util.ArrayList;
import java.util.List;

/** A queue of steering or follow-up messages; not thread-safe, the agent guards it. */
final class MessageQueue {

    private final List<AgentMessage> messages = new ArrayList<>();
    private final QueueMode mode;

    MessageQueue(QueueMode mode) {
        this.mode = mode;
    }

    void add(AgentMessage message) {
        messages.add(message);
    }

    boolean isEmpty() {
        return messages.isEmpty();
    }

    int size() {
        return messages.size();
    }

    /**
     * Removes the messages to deliver next: the first one, or all of them in {@link QueueMode#ALL}.
     *
     * @return the removed messages, possibly empty
     */
    List<AgentMessage> drain() {
        if (messages.isEmpty()) {
            return List.of();
        }
        int count = mode == QueueMode.ALL ? messages.size() : 1;
        List<AgentMessage> drained = List.copyOf(messages.subList(0, count));
        messages.subList(0, count).clear();
        return drained;
    }

    /**
     * Removes every message.
     *
     * @return the removed messages, oldest first
     */
    List<AgentMessage> clear() {
        List<AgentMessage> removed = List.copyOf(messages);
        messages.clear();
        return removed;
    }
}
