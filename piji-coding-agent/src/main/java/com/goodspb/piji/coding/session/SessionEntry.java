package com.goodspb.piji.coding.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.UserContent;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * One line of a session file after the header. Every entry has an id and the id of its parent, so the
 * entries of a file form a tree; the root's parent is {@code null}.
 */
public sealed interface SessionEntry {

    /**
     * Returns the entry's id, eight hex digits when piji or Pi wrote it.
     *
     * @return the id
     */
    String id();

    /**
     * Returns the id of the parent entry.
     *
     * @return the parent id, or {@code null} for a root
     */
    @Nullable String parentId();

    /**
     * Returns when the entry was written.
     *
     * @return the time
     */
    Instant timestamp();

    /**
     * A transcript message: a model message, a {@link com.goodspb.piji.session.SessionMessage.CustomMessage} or a
     * {@link com.goodspb.piji.coding.CodingMessage.BashExecution}.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param message the message
     */
    record MessageEntry(String id, @Nullable String parentId, Instant timestamp, AgentMessage message)
            implements SessionEntry {}

    /**
     * The user changed the thinking level.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param thinkingLevel Pi's lowercase level name, such as {@code high}
     */
    record ThinkingLevelChangeEntry(String id, @Nullable String parentId, Instant timestamp, String thinkingLevel)
            implements SessionEntry {}

    /**
     * The user changed the model.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param provider the provider name
     * @param modelId the model id
     */
    record ModelChangeEntry(String id, @Nullable String parentId, Instant timestamp, String provider, String modelId)
            implements SessionEntry {}

    /**
     * Older history was compacted into a summary. The context keeps the entries from {@code firstKeptEntryId}
     * on.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param summary the summary of the compacted history
     * @param firstKeptEntryId the first entry the context still holds
     * @param tokensBefore the context size before compaction
     * @param systemMessage the complete prompt and tool state at this point, if recorded
     * @param details data about the compaction that the model does not see; piji's own compactions record the
     *     files read and modified ({@code readFiles}, {@code modifiedFiles}), so the next one can carry them on
     */
    record CompactionEntry(
            String id, @Nullable String parentId, Instant timestamp, String summary, String firstKeptEntryId,
            long tokensBefore, @Nullable SystemMessage systemMessage, @Nullable JsonNode details)
            implements SessionEntry {}

    /**
     * The summary of the branch the conversation left when it moved to this entry's parent.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param fromId the entry the conversation left, or {@code root}
     * @param summary the summary text
     */
    record BranchSummaryEntry(String id, @Nullable String parentId, Instant timestamp, String fromId, String summary)
            implements SessionEntry {}

    /**
     * Application data kept in the session. It never reaches the model.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param customType identifies who wrote the entry
     * @param data the data, if any
     */
    record CustomEntry(String id, @Nullable String parentId, Instant timestamp, String customType,
            @Nullable JsonNode data) implements SessionEntry {}

    /**
     * An application message that reaches the model as a user message.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param customType identifies who wrote the entry
     * @param content the text and images the model sees
     * @param details data for the application only
     * @param display whether a UI shows the message
     */
    record CustomMessageEntry(
            String id, @Nullable String parentId, Instant timestamp, String customType, List<UserContent> content,
            @Nullable JsonNode details, boolean display) implements SessionEntry {

        /** Copies the content. */
        public CustomMessageEntry {
            content = List.copyOf(content);
        }
    }

    /**
     * Sets or clears the bookmark label of another entry.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param targetId the labeled entry
     * @param label the label, or {@code null} to clear it
     */
    record LabelEntry(String id, @Nullable String parentId, Instant timestamp, String targetId,
            @Nullable String label) implements SessionEntry {}

    /**
     * An entry of a kind piji does not use, such as Pi's {@code usage} or {@code session_info}. It keeps its
     * place in the tree and is written back unchanged, but adds nothing to the context.
     *
     * @param id the entry id
     * @param parentId the parent id
     * @param timestamp when the entry was written
     * @param type the entry's {@code type}
     * @param raw the whole line as read
     */
    record UnknownEntry(String id, @Nullable String parentId, Instant timestamp, String type, JsonNode raw)
            implements SessionEntry {}
}
