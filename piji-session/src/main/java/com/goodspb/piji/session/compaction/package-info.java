/**
 * Context compaction: when a conversation nears the model's context window, the older part is replaced by a
 * summary and the recent part is kept. Everything here works on a list of messages, however it is stored:
 * {@link com.goodspb.piji.session.compaction.ContextTokens} measures it,
 * {@link com.goodspb.piji.session.compaction.CompactionPlan} picks where to cut and
 * {@link com.goodspb.piji.session.compaction.Summarizer} writes the summary.
 */
@NullMarked
package com.goodspb.piji.session.compaction;

import org.jspecify.annotations.NullMarked;
