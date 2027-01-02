package com.goodspb.piji.session.compaction;

import com.goodspb.piji.ai.Usage;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * The outcome of compacting a session, ready to be written as a compaction entry.
 *
 * @param summary the summary, followed by the text of the collected details
 * @param firstKeptEntryId the first entry the context keeps
 * @param tokensBefore the context size before compaction
 * @param usage the tokens the summarization requests used
 * @param details the collected {@linkplain CompactionDetails details}, handed to the next compaction, if any
 */
public record CompactionResult(String summary, String firstKeptEntryId, long tokensBefore, Usage usage,
        @Nullable JsonNode details) {}
