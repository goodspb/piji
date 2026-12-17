package com.goodspb.piji.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.goodspb.piji.ai.RetryPolicy;
import java.time.Duration;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

class RetryBackoffTest {

    @RepeatedTest(20)
    void backoffDoublesWithJitterAndIsCapped() {
        var policy = RetryPolicy.DEFAULT;

        assertThat(Retry.backoff(0, policy).toMillis()).isBetween(375L, 500L);
        assertThat(Retry.backoff(1, policy).toMillis()).isBetween(750L, 1000L);
        assertThat(Retry.backoff(2, policy).toMillis()).isBetween(1500L, 2000L);
        assertThat(Retry.backoff(10, policy).toMillis()).isBetween(6000L, 8000L);
        assertThat(Retry.backoff(100, policy).toMillis()).isBetween(6000L, 8000L);
    }

    @Test
    void requestedWaitIsUsedUpToTheLimit() {
        var error = new ProviderException("busy", 429, Duration.ofSeconds(5), true);

        assertThat(Retry.delay(error, 0, RetryPolicy.DEFAULT)).isEqualTo(Duration.ofSeconds(5));
        var noLimit = new RetryPolicy(3, Duration.ofMillis(500), Duration.ZERO);
        var longWait = new ProviderException("busy", 429, Duration.ofHours(1), true);
        assertThat(Retry.delay(longWait, 0, noLimit)).isEqualTo(Duration.ofHours(1));
        assertThatThrownBy(() -> Retry.delay(longWait, 0, RetryPolicy.DEFAULT))
                .isInstanceOf(ProviderException.class)
                .hasMessage("Server requested 3600s retry delay (max: 60s). busy");
    }

    @Test
    void policyRejectsNegativeValues() {
        assertThatThrownBy(() -> new RetryPolicy(-1, Duration.ZERO, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
