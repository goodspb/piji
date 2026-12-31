package com.goodspb.piji.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.UserMessage;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class AnthropicProviderTest {

    private static final ModelCost PRICES = new ModelCost(3, 15, 0.3, 3.75);
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private FakeServer server;
    private Model model;
    private AnthropicProvider provider;

    @BeforeEach
    void setUp() throws IOException {
        server = new FakeServer("anthropic-messages");
        model = new Model(
                "claude-test", "Claude Test", "anthropic", Api.ANTHROPIC_MESSAGES, server.baseUrl(), true,
                Set.of(InputType.TEXT, InputType.IMAGE), 200_000, 32_000, PRICES, Map.of("x-model-header", "m"));
        provider = new AnthropicProvider(CLIENT, name -> null);
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private static Context hello() {
        return Context.of("You are terse.", List.of(), List.of(UserMessage.of("Hi")));
    }

    private static StreamOptions withKey() {
        return StreamOptions.defaults().withApiKey("sk-test");
    }

    private static List<AssistantEvent> drain(AssistantEventStream stream) {
        var events = new ArrayList<AssistantEvent>();
        try (stream) {
            stream.forEach(events::add);
        }
        return events;
    }

    private static List<String> kinds(List<AssistantEvent> events) {
        return events.stream().map(e -> e.getClass().getSimpleName()).toList();
    }

    @Test
    void streamsTextWithUsageAndCost() {
        server.fixture("text.sse");

        var events = drain(provider.stream(model, hello(), withKey()));

        assertThat(kinds(events)).containsExactly(
                "Start", "TextStart", "TextDelta", "TextDelta", "TextEnd", "Done");
        AssistantMessage message = events.getLast().partial();
        assertThat(message.text()).isEqualTo("Hello, world!");
        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(message.api()).isEqualTo(Api.ANTHROPIC_MESSAGES);
        assertThat(message.model()).isEqualTo("claude-test");
        var usage = message.usage();
        assertThat(usage.input()).isEqualTo(25);
        assertThat(usage.output()).isEqualTo(12);
        assertThat(usage.cacheRead()).isEqualTo(2000);
        assertThat(usage.cacheWrite()).isEqualTo(100);
        assertThat(usage.totalTokens()).isEqualTo(2137);
        assertThat(usage.cost().total()).isCloseTo(
                (25 * 3 + 12 * 15 + 2000 * 0.3 + 100 * 3.75) / 1_000_000, org.assertj.core.data.Offset.offset(1e-12));
    }

    @Test
    void sendsHeadersAndBody() {
        server.fixture("text.sse");

        drain(provider.stream(model, hello(), withKey().withThinking(ThinkingLevel.MEDIUM)));

        var request = server.lastRequest();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1/messages");
        assertThat(request.header("x-api-key")).isEqualTo("sk-test");
        assertThat(request.header("anthropic-version")).isEqualTo("2023-06-01");
        assertThat(request.header("anthropic-beta")).isEqualTo("interleaved-thinking-2025-05-14");
        assertThat(request.header("x-model-header")).isEqualTo("m");
        assertThat(request.body().path("model").asString()).isEqualTo("claude-test");
        assertThat(request.body().path("stream").asBoolean()).isTrue();
        assertThat(request.body().path("thinking").path("budget_tokens").asInt()).isEqualTo(8192);
    }

    @Test
    void requestHeadersOverrideModelHeaders() {
        server.fixture("text.sse");
        var options = withKey().withHeaders(Map.of("x-model-header", "request"));

        drain(provider.stream(model, hello(), options));

        assertThat(server.lastRequest().header("x-model-header")).isEqualTo("request");
    }

    @Test
    void streamsThinkingRedactedThinkingAndToolCalls() {
        server.fixture("thinking-tool-use.sse");

        var events = drain(provider.stream(model, hello(), withKey()));

        assertThat(kinds(events)).containsExactly(
                "Start",
                "ThinkingStart", "ThinkingDelta", "ThinkingDelta", "ThinkingEnd",
                "ThinkingStart", "ThinkingEnd",
                "TextStart", "TextDelta", "TextEnd",
                "ToolCallStart", "ToolCallDelta", "ToolCallDelta", "ToolCallDelta", "ToolCallEnd",
                "Done");
        AssistantMessage message = events.getLast().partial();
        assertThat(message.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(message.content()).hasSize(4);
        assertThat(message.content().get(0)).isEqualTo(new ThinkingContent(
                "The user wants the weather. I should call the tool.", "EqQBCgIYAhIM1gbcDa9GJwZA2b3h", false));
        assertThat(message.content().get(1)).isEqualTo(
                new ThinkingContent("", "EmwKAhgBEgy3va3pzix/LafPsn4a", true));
        assertThat(message.content().get(2)).isEqualTo(new TextContent("Let me check."));
        var call = (ToolCall) message.content().get(3);
        assertThat(call.id()).isEqualTo("toolu_01");
        assertThat(call.name()).isEqualTo("get_weather");
        assertThat(call.argumentsError()).isNull();
        assertThat(call.arguments().path("location").asString()).isEqualTo("San Francisco, CA");
        assertThat(call.arguments().path("unit").asString()).isEqualTo("celsius");
    }

    @Test
    void maxTokensKeepsTheCutToolCallWithAnArgumentsError() {
        server.fixture("max-tokens.sse");

        var message = provider.stream(model, hello(), withKey()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.LENGTH);
        var call = (ToolCall) message.content().get(1);
        assertThat(call.argumentsError()).startsWith("Invalid tool call arguments");
    }

    @Test
    void errorEventEndsWithErrorAndKeepsPartialText() {
        server.fixture("overloaded-mid-stream.sse");

        var message = provider.stream(model, hello(), withKey()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Anthropic stream error (overloaded_error): Overloaded");
        assertThat(message.text()).isEqualTo("Partial");
    }

    @Test
    void streamWithoutMessageStopIsAnError() {
        server.fixture("truncated.sse");

        var message = provider.stream(model, hello(), withKey()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Anthropic stream ended before message_stop");
    }

    @Test
    void refusalIsAnErrorWithTheExplanation() {
        server.fixture("refusal.sse");

        var message = provider.stream(model, hello(), withKey()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("I can't help with that.");
    }

    @Test
    void httpErrorCarriesTheProviderMessage() {
        server.status(400, """
                {"type":"error","error":{"type":"invalid_request_error","message":"max_tokens: too large"}}""",
                Map.of("content-type", "application/json"));

        var events = drain(provider.stream(model, hello(), withKey()));

        assertThat(kinds(events)).containsExactly("Error");
        var message = events.getLast().partial();
        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage())
                .isEqualTo("Anthropic API error 400 (invalid_request_error): max_tokens: too large");
    }

    @Test
    void missingApiKeyFailsWithoutARequest() {
        var message = provider.stream(model, hello(), StreamOptions.defaults()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("ANTHROPIC_API_KEY");
        assertThat(server.requests()).isEmpty();
    }

    @Test
    void apiKeyFallsBackToTheEnvironment() {
        server.fixture("text.sse");
        var fromEnv = new AnthropicProvider(CLIENT, name -> name.equals("ANTHROPIC_API_KEY") ? "sk-env" : null);

        fromEnv.stream(model, hello(), StreamOptions.defaults()).result();

        assertThat(server.lastRequest().header("x-api-key")).isEqualTo("sk-env");
    }

    @Test
    void cancellingMidStreamAborts() throws InterruptedException {
        var release = new CountDownLatch(1);
        server.stalled("""
                event: message_start
                data: {"type":"message_start","message":{"id":"m","model":"claude-test","usage":{"input_tokens":1,"output_tokens":1}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hel"}}

                """, release);
        var cancel = CancellationToken.create();
        var events = new ArrayList<AssistantEvent>();

        try (var stream = provider.stream(model, hello(), withKey().withCancel(cancel))) {
            for (AssistantEvent event : stream) {
                events.add(event);
                if (event instanceof AssistantEvent.TextDelta) {
                    cancel.cancel();
                }
            }
        } finally {
            release.countDown();
        }

        var last = events.getLast();
        assertThat(last).isInstanceOf(AssistantEvent.Error.class);
        assertThat(last.partial().stopReason()).isEqualTo(StopReason.ABORTED);
        assertThat(last.partial().text()).isEqualTo("Hel");
    }

    @Test
    void cancellingBeforeTheResponseAborts() {
        var release = new CountDownLatch(1);
        server.stalled("", release);
        var cancel = CancellationToken.create();
        var stream = provider.stream(model, hello(), withKey().withCancel(cancel));

        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(Duration.ofMillis(200));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            cancel.cancel();
        });
        var message = stream.result();
        release.countDown();

        assertThat(message.stopReason()).isEqualTo(StopReason.ABORTED);
    }

    @Test
    void acceptsCommonBaseUrlForms() {
        for (String suffix : List.of("", "/", "/v1", "/v1/")) {
            server.fixture("text.sse");

            provider.stream(model.withBaseUrl(server.baseUrl() + "/proxy" + suffix), hello(), withKey()).result();

            assertThat(server.lastRequest().path()).isEqualTo("/proxy/v1/messages");
        }
    }

    @Test
    void anErrorEndsTheStream() {
        var broken = new AnthropicProvider(CLIENT, name -> {
            throw new AssertionError("broken setup");
        });

        var message = broken.stream(model, hello(), StreamOptions.defaults()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("broken setup");
    }
}
