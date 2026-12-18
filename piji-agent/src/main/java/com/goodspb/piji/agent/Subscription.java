package com.goodspb.piji.agent;

/**
 * A registered event listener; close it to stop receiving events.
 */
@FunctionalInterface
public interface Subscription extends AutoCloseable {

    /** Removes the listener. Closing twice does nothing. */
    @Override
    void close();
}
