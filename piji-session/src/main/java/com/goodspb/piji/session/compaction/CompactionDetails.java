package com.goodspb.piji.session.compaction;

import com.goodspb.piji.agent.AgentMessage;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Collects facts from the messages a compaction removes that must not depend on what the model writes, such as
 * the files a coding agent changed. They are appended to the summary, so the model keeps seeing them, and recorded
 * with it, so the next compaction can carry them on.
 */
@FunctionalInterface
public interface CompactionDetails {

    /** Collects nothing. */
    CompactionDetails NONE = (messages, previous) -> new Collected("", null);

    /**
     * Collects the details of a compaction.
     *
     * @param messages every message being summarized, oldest first
     * @param previous the data the previous compaction recorded, if any
     * @return what to add to the summary
     */
    Collected collect(List<AgentMessage> messages, @Nullable JsonNode previous);

    /**
     * What was collected.
     *
     * @param text the text added to the end of the summary as it is, or an empty string
     * @param data the same facts as JSON, for the application to store with the summary, if any
     */
    record Collected(String text, @Nullable JsonNode data) {}
}
