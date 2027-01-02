/**
 * What a long-lived conversation needs besides the agent loop: the {@link com.goodspb.piji.session.SessionMessage
 * messages} a session adds to the transcript, such as the summary that stands for older history, and the
 * {@linkplain com.goodspb.piji.session.compaction compaction} that writes that summary.
 */
@NullMarked
package com.goodspb.piji.session;

import org.jspecify.annotations.NullMarked;
