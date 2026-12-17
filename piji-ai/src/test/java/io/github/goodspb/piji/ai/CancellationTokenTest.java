package io.github.goodspb.piji.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CancellationTokenTest {

    @Test
    void newTokenIsNotCancelled() {
        assertThat(CancellationToken.create().isCancelled()).isFalse();
    }

    @Test
    void cancelRunsCallbacksExactlyOnce() {
        var token = CancellationToken.create();
        var calls = new AtomicInteger();
        token.onCancel(calls::incrementAndGet);

        token.cancel();
        token.cancel();

        assertThat(token.isCancelled()).isTrue();
        assertThat(calls).hasValue(1);
    }

    @Test
    void callbackRegisteredAfterCancelRunsImmediately() {
        var token = CancellationToken.create();
        token.cancel();
        var calls = new AtomicInteger();

        token.onCancel(calls::incrementAndGet);

        assertThat(calls).hasValue(1);
    }

    @Test
    void closedRegistrationDoesNotRun() {
        var token = CancellationToken.create();
        var calls = new AtomicInteger();
        var registration = token.onCancel(calls::incrementAndGet);

        registration.close();
        token.cancel();

        assertThat(calls).hasValue(0);
    }

    @Test
    void throwingCallbackDoesNotStopOthers() {
        var token = CancellationToken.create();
        var calls = new AtomicInteger();
        token.onCancel(() -> {
            throw new IllegalStateException("boom");
        });
        token.onCancel(calls::incrementAndGet);

        assertThatThrownBy(token::cancel).isInstanceOf(IllegalStateException.class).hasMessage("boom");
        assertThat(calls).hasValue(1);
        assertThat(token.isCancelled()).isTrue();
    }

    @Test
    void noneTokenIgnoresCancel() {
        var token = CancellationToken.none();
        var calls = new AtomicInteger();
        token.onCancel(calls::incrementAndGet);

        token.cancel();

        assertThat(token.isCancelled()).isFalse();
        assertThat(calls).hasValue(0);
    }
}
