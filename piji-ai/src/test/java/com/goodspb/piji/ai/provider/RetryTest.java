package com.goodspb.piji.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.RetryPolicy;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.UserMessage;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Retries through a real HTTP exchange; the providers share the logic, so Anthropic stands for both. */
@Timeout(20)
class RetryTest {

    private static final String OVERLOADED = """
            {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}""";
    private static final RetryPolicy FAST = new RetryPolicy(3, Duration.ofMillis(1), Duration.ofSeconds(60));

    private FakeServer server;
    private Model model;
    private final AnthropicProvider provider = new AnthropicProvider(HttpClient.newHttpClient(), name -> null);

    @BeforeEach
    void setUp() throws IOException {
        server = new FakeServer("anthropic-messages");
        model = new Model("claude-test", "Claude Test", "anthropic", Api.ANTHROPIC_MESSAGES, server.baseUrl(), false,
                Set.of(InputType.TEXT), 200_000, 1000, ModelCost.FREE, Map.of());
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private StreamOptions options(RetryPolicy retry) {
        return StreamOptions.defaults().withApiKey("sk-test").withRetry(retry);
    }

    private static Context hello() {
        return new Context(List.of(UserMessage.of("Hi")));
    }

    @Test
    void overloadedAndServerErrorsAreRetried() {
        server.status(529, OVERLOADED, Map.of())
                .status(503, "unavailable", Map.of())
                .fixture("text.sse");

        var message = provider.stream(model, hello(), options(FAST)).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(message.text()).isEqualTo("Hello, world!");
        assertThat(server.requests()).hasSize(3);
    }

    @Test
    void retriesStopAtTheLimitWithTheLastError() {
        for (int i = 0; i < 4; i++) {
            server.status(529, OVERLOADED, Map.of());
        }

        var message = provider.stream(model, hello(), options(FAST)).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Anthropic API error 529 (overloaded_error): Overloaded");
        assertThat(server.requests()).hasSize(4);
    }

    @Test
    void clientErrorsAreNotRetried() {
        server.status(400, "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"bad\"}}", Map.of());

        var message = provider.stream(model, hello(), options(FAST)).result();

        assertThat(message.errorMessage()).isEqualTo("Anthropic API error 400 (invalid_request_error): bad");
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    void shouldRetryHeaderOverridesTheStatus() {
        server.status(500, "no", Map.of("x-should-retry", "false"));
        var message = provider.stream(model, hello(), options(FAST)).result();
        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(server.requests()).hasSize(1);

        server.status(400, "conflict-ish", Map.of("x-should-retry", "true")).fixture("text.sse");
        assertThat(provider.stream(model, hello(), options(FAST)).result().stopReason()).isEqualTo(StopReason.STOP);
        assertThat(server.requests()).hasSize(3);
    }

    @Test
    void retryAfterMillisIsHonoured() {
        server.status(429, "slow down", Map.of("retry-after-ms", "300")).fixture("text.sse");
        long start = System.nanoTime();

        var message = provider.stream(model, hello(), options(FAST)).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(300));
    }

    @Test
    void tooLongARequestedWaitFailsAtOnce() {
        server.status(429, "{\"error\":{\"type\":\"rate_limit_error\",\"message\":\"Daily limit\"}}",
                Map.of("retry-after", "3600"));

        var message = provider.stream(model, hello(), options(FAST)).result();

        assertThat(message.errorMessage()).isEqualTo(
                "Server requested 3600s retry delay (max: 60s). Anthropic API error 429 (rate_limit_error): Daily limit");
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    void noRetriesWithTheNonePolicy() {
        server.status(529, OVERLOADED, Map.of());

        provider.stream(model, hello(), options(RetryPolicy.NONE)).result();

        assertThat(server.requests()).hasSize(1);
    }

    @Test
    void cancellingDuringTheWaitAborts() {
        server.status(429, "wait", Map.of("retry-after", "30"));
        var cancel = CancellationToken.create();
        var slow = new RetryPolicy(3, Duration.ofMillis(1), Duration.ZERO);
        var stream = provider.stream(model, hello(), options(slow).withCancel(cancel));

        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            cancel.cancel();
        });
        long start = System.nanoTime();
        var message = stream.result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ABORTED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    void connectionFailuresAreRetried() throws IOException {
        // A port nothing listens on: every attempt is refused.
        int port;
        try (var probe = new java.net.ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        var unreachable = model.withBaseUrl("http://127.0.0.1:" + port);

        var message = provider.stream(unreachable, hello(), options(FAST)).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("ConnectException");
    }
}
