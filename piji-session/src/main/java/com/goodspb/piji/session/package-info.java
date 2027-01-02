/**
 * Conversations that outlive one run of the agent. A {@link com.goodspb.piji.session.Session} is a tree of
 * {@linkplain com.goodspb.piji.session.SessionEntry entries} in a {@link com.goodspb.piji.session.SessionStore},
 * which an application can implement on its own database with the JSON of
 * {@link com.goodspb.piji.session.SessionEntryCodec}. {@link com.goodspb.piji.session.SessionMessage}s are the
 * messages a session adds to the transcript, and {@linkplain com.goodspb.piji.session.compaction compaction}
 * replaces older history with a summary. {@link com.goodspb.piji.session.SessionAgent} puts it together: an agent
 * that records its conversation in a session and compacts it when needed.
 */
@NullMarked
package com.goodspb.piji.session;

import org.jspecify.annotations.NullMarked;
