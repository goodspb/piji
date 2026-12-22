package com.goodspb.piji.examples.http;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Writes server-sent events to a response, flushing each one so the client sees it at once. The agent's events
 * arrive on its own thread, so writes are serialized. Once a write fails, because the client went away, the
 * stream stays failed and later events are dropped.
 */
final class SseStream implements AutoCloseable {

    private final OutputStream out;
    private boolean failed;

    /**
     * Creates the stream; the response headers must already be sent.
     *
     * @param out the response body
     */
    SseStream(OutputStream out) {
        this.out = out;
    }

    /**
     * Sends an event.
     *
     * @param event the event
     * @return {@code false} if the client is gone
     */
    synchronized boolean send(SseEvent event) {
        if (failed) {
            return false;
        }
        try {
            out.write(event.frame().getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (IOException e) {
            failed = true;
            return false;
        }
    }

    /** Ends the response. */
    @Override
    public synchronized void close() {
        try {
            out.close();
        } catch (IOException e) {
            // The client is gone; there is nothing left to tell it.
        }
    }
}
