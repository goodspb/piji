package com.goodspb.piji.coding.extension;

/**
 * Handles agent events.
 *
 * @param <E> the event type
 */
@FunctionalInterface
public interface EventHandler<E> {

    /**
     * Handles an event. Runs on the agent's thread, so it should return quickly.
     *
     * @param event the event
     * @param ctx the session
     */
    void handle(E event, ExtensionContext ctx);
}
