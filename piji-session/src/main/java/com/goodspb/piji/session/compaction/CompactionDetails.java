package com.goodspb.piji.session.compaction;

import com.goodspb.piji.agent.AgentMessage;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Collects facts from the messages a compaction removes that must not depend on what the model writes, such as
 * the files a coding agent changed. They are appended to the summary, so the model keeps seeing them.
 */
@FunctionalInterface
public interface CompactionDetails {

    /** Collects nothing. */
    CompactionDetails NONE = messages -> new Collected("", null);

    /**
     * Collects the details of a compaction.
     *
     * @param messages every message being summarized, oldest first
     * @return what to add to the summary
     */
    Collected collect(List<AgentMessage> messages);

    /**
     * What was collected.
     *
     * @param text the text added to the end of the summary as it is, or an empty string
     * @param data the same facts as JSON, for the application to store with the summary, if any
     */
    record Collected(String text, @Nullable JsonNode data) {}
}
