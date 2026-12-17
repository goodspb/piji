package io.github.goodspb.piji.ai;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A thread-safe, one-way cancellation signal shared between a caller and the work it started.
 *
 * <p>Once cancelled, a token stays cancelled. Callbacks registered with {@link #onCancel(Runnable)} run
 * exactly once: on the thread that calls {@link #cancel()}, or immediately on the registering thread if
 * the token is already cancelled.
 */
public final class CancellationToken {

    private static final CancellationToken NONE = new CancellationToken();

    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final List<Runnable> callbacks = new CopyOnWriteArrayList<>();

    private CancellationToken() {}

    /**
     * Creates a new, not yet cancelled token.
     *
     * @return a fresh token
     */
    public static CancellationToken create() {
        return new CancellationToken();
    }

    /**
     * Returns a shared token for work that is never cancelled. Calling {@link #cancel()} on it has no effect.
     *
     * @return the shared never-cancelled token
     */
    public static CancellationToken none() {
        return NONE;
    }

    /**
     * Cancels this token and runs every registered callback. Later calls do nothing.
     * A callback that throws does not prevent the remaining callbacks from running.
     */
    public void cancel() {
        if (this == NONE || !cancelled.compareAndSet(false, true)) {
            return;
        }
        RuntimeException first = null;
        for (Runnable callback : callbacks) {
            try {
                callback.run();
            } catch (RuntimeException e) {
                if (first == null) {
                    first = e;
                } else {
                    first.addSuppressed(e);
                }
            }
        }
        callbacks.clear();
        if (first != null) {
            throw first;
        }
    }

    /**
     * Returns whether {@link #cancel()} has been called.
     *
     * @return {@code true} once cancelled
     */
    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * Registers a callback to run when this token is cancelled.
     *
     * @param callback the action to run; it should be fast and must not block
     * @return a registration that removes the callback when closed
     */
    public Registration onCancel(Runnable callback) {
        if (this == NONE) {
            return () -> {};
        }
        callbacks.add(callback);
        // Re-check after adding: cancel() may have drained the list between our checks.
        if (cancelled.get() && callbacks.remove(callback)) {
            callback.run();
        }
        return () -> callbacks.remove(callback);
    }

    /**
     * Handle returned by {@link #onCancel(Runnable)}; closing it unregisters the callback.
     */
    @FunctionalInterface
    public interface Registration extends AutoCloseable {
        /** Unregisters the callback. Safe to call more than once. */
        @Override
        void close();
    }
}
