package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class WorkingIndicatorTest {

    private final AtomicReference<@Nullable String> message = new AtomicReference<>();
    private final BlockingQueue<Optional<String>> lines = new LinkedBlockingQueue<>();
    private final WorkingIndicator indicator =
            new WorkingIndicator(Theme.PLAIN, message::get, line -> lines.add(Optional.ofNullable(line)));

    @Test
    void spinsUntilThereIsNoMessageAndCanStartAgain() throws Exception {
        message.set("Working");
        indicator.wake();
        indicator.wake();
        assertThat(lines.take()).contains("⠋ Working");
        assertThat(lines.take()).contains("⠙ Working");

        message.set("Compacting");
        awaitLine("Compacting");
        message.set(null);
        awaitCleared();

        message.set("Again");
        indicator.wake();
        awaitLine("Again");
        message.set(null);
        awaitCleared();
    }

    @Test
    void staysAwayWithoutAMessage() throws Exception {
        indicator.wake();
        assertThat(lines.poll(200, TimeUnit.MILLISECONDS)).isNull();
    }

    private void awaitLine(String text) throws InterruptedException {
        while (!lines.take().orElse("").endsWith(" " + text)) {
            // An earlier frame.
        }
    }

    private void awaitCleared() throws InterruptedException {
        while (lines.take().isPresent()) {
            // An earlier frame.
        }
    }
}
