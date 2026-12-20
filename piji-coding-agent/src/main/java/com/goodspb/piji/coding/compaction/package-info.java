/**
 * Context compaction, a port of Pi's: when the conversation nears the model's context window, the older part is
 * replaced by a summary and the recent part is kept. This package estimates context size, picks where to cut and
 * turns the conversation into text for the summary.
 */
@NullMarked
package com.goodspb.piji.coding.compaction;

import org.jspecify.annotations.NullMarked;
