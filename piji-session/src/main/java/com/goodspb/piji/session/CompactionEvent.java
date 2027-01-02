package com.goodspb.piji.session;

import com.goodspb.piji.session.compaction.CompactionResult;
import org.jspecify.annotations.Nullable;

/**
 * A compaction starting or ending, Pi's {@code compaction_start} and {@code compaction_end} session events.
 * Listeners added with {@link SessionAgent#subscribeCompaction} receive them on the thread that compacts.
 */
public sealed interface CompactionEvent {

    /** Why a compaction runs. */
    enum Reason {
        /** The user asked for it, as with {@code /compact}. */
        MANUAL,
        /** The context grew past the model's window minus {@code reserveTokens}. */
        THRESHOLD,
        /** The model rejected the context as too long, or its response was cut short by it. */
        OVERFLOW
    }

    /**
     * Why the compaction runs.
     *
     * @return the reason
     */
    Reason reason();

    /**
     * A compaction started.
     *
     * @param reason why it runs
     */
    record Start(Reason reason) implements CompactionEvent {}

    /**
     * A compaction ended.
     *
     * @param reason why it ran
     * @param result the summary written, or {@code null} if the compaction failed or was cancelled
     * @param aborted whether it was cancelled
     * @param willRetry whether the interrupted turn runs again, after an overflow
     * @param errorMessage what went wrong, or {@code null} if it succeeded or was cancelled
     */
    record End(Reason reason, @Nullable CompactionResult result, boolean aborted, boolean willRetry,
            @Nullable String errorMessage) implements CompactionEvent {}
}
