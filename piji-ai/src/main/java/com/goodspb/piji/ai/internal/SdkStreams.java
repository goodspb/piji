package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantStream;
import com.goodspb.piji.ai.StopReason;
import java.io.IOException;
import java.util.Objects;

/** What the runners of the vendor SDKs share: reading a response until it ends or is cancelled. */
final class SdkStreams {

    private SdkStreams() {}

    /** Reads events until the response ends, and returns what ends the stream. */
    interface Reading {
        Runnable run() throws IOException;
    }

    /**
     * Reads a response on the calling thread and ends the stream.
     *
     * @param stream the stream to end
     * @param reading reads the events; it must stop when the stream is cancelled
     * @throws IOException if reading fails
     */
    static void read(AssistantStream stream, Reading reading) throws IOException {
        Thread reader = Thread.currentThread();
        // Interrupting the reader unblocks a pending read; the caller closes the body.
        var registration = stream.cancellation().onCancel(reader::interrupt);
        try {
            Runnable finish = reading.run();
            if (stream.isCancelled()) {
                stream.error(StopReason.ABORTED, "Request was aborted");
            } else {
                finish.run();
            }
        } finally {
            registration.close();
        }
    }

    /**
     * Ends the stream with a provider's error, or as aborted if the request was cancelled.
     *
     * @param stream the stream to end
     * @param name the provider name, for an error without a message
     * @param e the error
     */
    static void fail(AssistantStream stream, String name, ProviderException e) {
        if (stream.isCancelled()) {
            stream.fail(e);
        } else {
            stream.error(StopReason.ERROR, Objects.requireNonNullElse(e.getMessage(), name + " request failed"));
        }
    }
}
