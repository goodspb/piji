package com.goodspb.piji.ai;

/**
 * A blocking stream of {@link AssistantEvent}s for one model request.
 *
 * <p>Read it with a plain for-each loop, ideally on a virtual thread; no reactive framework is needed. The
 * stream can be iterated only once. It never throws for model or network failures: those end the stream
 * with an {@link AssistantEvent.Error} event instead.
 *
 * <pre>{@code
 * try (var stream = PijiAi.stream(model, context, options)) {
 *     for (AssistantEvent event : stream) {
 *         if (event instanceof AssistantEvent.TextDelta delta) {
 *             System.out.print(delta.delta());
 *         }
 *     }
 *     AssistantMessage message = stream.result();
 * }
 * }</pre>
 */
public interface AssistantEventStream extends Iterable<AssistantEvent>, AutoCloseable {

    /**
     * Waits until the response ends and returns the final message. Works whether or not the events were
     * iterated. If the calling thread is interrupted, the request is cancelled and an aborted message with
     * the content received so far is returned.
     *
     * @return the final message; its stop reason tells whether it succeeded
     */
    AssistantMessage result();

    /**
     * Cancels the request if it is still running. Events not yet read are discarded. Safe to call more than
     * once, and after the stream has ended.
     */
    @Override
    void close();
}
