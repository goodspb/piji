package com.goodspb.piji.agent;

import java.util.List;

/** Where a running loop takes queued messages from. The agent drains its queues through this. */
interface LoopQueues {

    /** Queues that are always empty. */
    LoopQueues NONE = new LoopQueues() {
        @Override
        public List<AgentMessage> takeSteering() {
            return List.of();
        }

        @Override
        public List<AgentMessage> takeFollowUps() {
            return List.of();
        }
    };

    /**
     * Removes and returns the steering messages to inject before the next request.
     *
     * @return the messages, possibly empty
     */
    List<AgentMessage> takeSteering();

    /**
     * Removes and returns the follow-up messages to inject when the run would otherwise stop.
     *
     * @return the messages, possibly empty
     */
    List<AgentMessage> takeFollowUps();
}
