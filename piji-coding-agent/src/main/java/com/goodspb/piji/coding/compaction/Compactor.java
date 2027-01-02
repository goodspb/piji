package com.goodspb.piji.coding.compaction;

import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.session.compaction.CompactionDetails;
import com.goodspb.piji.session.compaction.CompactionException;
import com.goodspb.piji.session.compaction.Summarizer;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes the summary of a {@link CompactionPreparation}, Pi's {@code compact}: a {@link Summarizer} that adds the
 * files read and modified to the summary.
 */
public final class Compactor {

    private Compactor() {}

    /**
     * The outcome of a compaction, ready to be written as a compaction entry.
     *
     * @param summary the summary, followed by the lists of files read and modified
     * @param firstKeptEntryId the first entry the context keeps
     * @param tokensBefore the context size before compaction
     * @param usage the tokens the summarization requests used
     * @param details the files read and modified, for the next compaction
     */
    public record Result(String summary, String firstKeptEntryId, long tokensBefore, Usage usage,
            ObjectNode details) {}

    /**
     * Summarizes a prepared compaction. The output limit is the model's own; the options otherwise apply as
     * given (API key, thinking level, cancellation, retries).
     *
     * @param preparation what to summarize
     * @param ai the client to call the model with
     * @param model the model that writes the summary
     * @param options request options
     * @param customInstructions what the summary should focus on, if anything
     * @return the summary
     * @throws CompactionException if a request fails, is cancelled, hits the output limit or calls a tool
     */
    public static Result compact(CompactionPreparation preparation, PijiAi ai, Model model, StreamOptions options,
            @Nullable String customInstructions) {
        FileOperations files = preparation.fileOperations();
        ObjectNode details = files.details();
        // The preparation already collected the files, including those of earlier compactions.
        Summarizer.Summary summary = new Summarizer(ai, model, options)
                .withDetails(messages -> new CompactionDetails.Collected(files.format(), details))
                .summarize(preparation.messagesToSummarize(),
                        preparation.splitTurn() ? preparation.turnPrefixMessages() : List.of(),
                        preparation.previousSummary(), customInstructions);
        return new Result(summary.text(), preparation.firstKeptEntryId(), preparation.tokensBefore(),
                summary.usage(), details);
    }
}
