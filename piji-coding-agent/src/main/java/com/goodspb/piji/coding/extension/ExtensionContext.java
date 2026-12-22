package com.goodspb.piji.coding.extension;

import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.session.SessionManager;
import java.nio.file.Path;

/** What a handler can read and do in its session, a subset of Pi's {@code ExtensionContext}. */
public interface ExtensionContext {

    /**
     * Returns the session's working directory.
     *
     * @return the directory
     */
    Path cwd();

    /**
     * Returns the current model.
     *
     * @return the model
     */
    Model model();

    /**
     * Returns the current thinking level.
     *
     * @return the level
     */
    ThinkingLevel thinkingLevel();

    /**
     * Returns whether no run and no compaction is active.
     *
     * @return {@code true} when idle
     */
    boolean isIdle();

    /**
     * Returns the session's store. Read from it only: writing to it bypasses the session.
     *
     * @return the session manager
     */
    SessionManager sessionManager();

    /**
     * Sends a user message: starts a run when idle, otherwise queues it as a follow-up.
     *
     * @param text the message
     */
    void sendUserMessage(String text);

    /** Aborts the current run, if any. */
    void abort();

    /**
     * Shows a message to the user, as Pi's {@code ctx.ui.notify}.
     *
     * @param message the message
     */
    void notify(String message);
}
