package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.ThinkingLevel;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What the current branch of a session resolves to.
 *
 * @param messages the transcript the agent continues from, with compacted history replaced by its summary
 * @param thinkingLevel the last thinking level on the branch, {@link ThinkingLevel#OFF} if none was recorded
 * @param model the last model on the branch, from model changes and assistant messages, if any
 */
public record SessionContext(List<AgentMessage> messages, ThinkingLevel thinkingLevel, @Nullable ModelRef model) {

    /** Copies the messages. */
    public SessionContext {
        messages = List.copyOf(messages);
    }

    /**
     * A model named by provider and id.
     *
     * @param provider the provider name
     * @param modelId the model id
     */
    public record ModelRef(String provider, String modelId) {}
}
