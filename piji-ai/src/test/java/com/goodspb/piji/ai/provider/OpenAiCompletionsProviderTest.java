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
import com.goodspb.piji.ai.RetryPolicy;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.UserMessage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class OpenAiCompletionsProviderTest {

    private static final ModelCost PRICES = new ModelCost(2, 8, 0.5, 0);
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private FakeServer server;
    private OpenAiCompletionsProvider provider;

    @BeforeEach
    void setUp() throws IOException {
        server = new FakeServer("openai-completions");
        provider = new OpenAiCompletionsProvider(CLIENT, name -> null);
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    /** A model on the fake server; the provider id picks the compat flags. */
    private Model model(String provider, boolean reasoning) {
        return new Model(provider + "-test", "Test", provider, Api.OPENAI_COMPLETIONS, server.baseUrl() + "/v1",
                reasoning, Set.of(InputType.TEXT, InputType.IMAGE), 128_000, 8192, PRICES, Map.of());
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
    void streamsTextWithCachedUsage() {
        server.fixture("text.sse");

        var events = drain(provider.stream(model("openai", false), hello(), withKey()));

        assertThat(kinds(events)).containsExactly("Start", "TextStart", "TextDelta", "TextDelta", "TextEnd", "Done");
        AssistantMessage message = events.getLast().partial();
        assertThat(message.text()).isEqualTo("Hello, world!");
        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(message.api()).isEqualTo(Api.OPENAI_COMPLETIONS);
        assertThat(message.usage().input()).isEqualTo(25);
        assertThat(message.usage().cacheRead()).isEqualTo(2000);
        assertThat(message.usage().output()).isEqualTo(12);
        assertThat(message.usage().totalTokens()).isEqualTo(2037);
        assertThat(message.usage().cost().total())
                .isCloseTo((25 * 2 + 12 * 8 + 2000 * 0.5) / 1_000_000, Offset.offset(1e-12));
    }

    @Test
    void sendsBearerKeyToChatCompletions() {
        server.fixture("text.sse");

        drain(provider.stream(model("openai", false), hello(), withKey()));

        var request = server.lastRequest();
        assertThat(request.path()).isEqualTo("/v1/chat/completions");
        assertThat(request.header("authorization")).isEqualTo("Bearer sk-test");
        assertThat(request.body().path("model").asString()).isEqualTo("openai-test");
        assertThat(request.body().path("stream").asBoolean()).isTrue();
        assertThat(request.body().at("/stream_options/include_usage").asBoolean()).isTrue();
    }

    @Test
    void streamsReasoningContentAndParallelToolCalls() {
        server.fixture("reasoning-tool-calls.sse");

        var events = drain(provider.stream(model("deepseek", true), hello(), withKey()));

        assertThat(kinds(events)).containsExactly(
                "Start",
                "ThinkingStart", "ThinkingDelta",
                "TextStart", "TextDelta",
                "ToolCallStart", "ToolCallStart", "ToolCallDelta", "ToolCallDelta", "ToolCallDelta",
                "ThinkingEnd", "TextEnd", "ToolCallEnd", "ToolCallEnd",
                "Done");
        AssistantMessage message = events.getLast().partial();
        assertThat(message.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(message.content().get(0))
                .isEqualTo(ThinkingContent.of("Need two files.", "reasoning_content"));
        assertThat(message.content().get(1)).isEqualTo(new TextContent(" Reading both."));
        var calls = message.toolCalls();
        assertThat(calls).extracting(ToolCall::id).containsExactly("call_a", "call_b");
        assertThat(calls.get(0).arguments().path("path").asString()).isEqualTo("a.txt");
        assertThat(calls.get(1).arguments().path("path").asString()).isEqualTo("b.txt");
        assertThat(message.usage().cacheRead()).isEqualTo(256);
        assertThat(message.usage().input()).isEqualTo(44);
    }

    @Test
    void onlyTheFirstReasoningFieldIsRead() {
        server.fixture("reasoning-field.sse");

        var message = provider.stream(model("openai", true), hello(), withKey()).result();

        assertThat(message.content().getFirst())
                .isEqualTo(ThinkingContent.of("Thinking via reasoning.", "reasoning_content"));
        assertThat(message.text()).isEqualTo("Done.");
        assertThat(message.usage().cacheRead()).isEqualTo(4);
    }

    @Test
    void contentFilterIsAnError() {
        server.fixture("content-filter.sse");

        var message = provider.stream(model("openai", false), hello(), withKey()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Provider finish_reason: content_filter");
        assertThat(message.text()).isEqualTo("Part");
    }

    @Test
    void streamWithoutFinishReasonIsAnError() {
        server.fixture("no-finish-reason.sse");

        var message = provider.stream(model("openai", false), hello(), withKey()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Stream ended without finish_reason");
    }

    @Test
    void errorChunkEndsTheStream() {
        server.fixture("stream-error.sse");

        var message = provider.stream(model("openrouter", false), hello(), withKey()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Stream error: Upstream provider error");
        assertThat(message.text()).isEqualTo("Hi");
    }

    @Test
    void httpErrorCarriesTheProviderMessage() {
        server.status(429, """
                {"error":{"message":"Rate limit reached","type":"requests","code":"rate_limit_exceeded"}}""",
                Map.of("retry-after", "2"));

        var options = withKey().withRetry(RetryPolicy.NONE);

        var message = provider.stream(model("openai", false), hello(), options).result();

        assertThat(message.errorMessage())
                .isEqualTo("OpenAI-compatible API error 429 (requests): Rate limit reached");
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    void apiKeyComesFromTheProvidersVariable() {
        server.fixture("text.sse");
        var fromEnv = new OpenAiCompletionsProvider(CLIENT, name -> name.equals("DEEPSEEK_API_KEY") ? "sk-ds" : null);

        fromEnv.stream(model("deepseek", false), hello(), StreamOptions.defaults()).result();

        assertThat(server.lastRequest().header("authorization")).isEqualTo("Bearer sk-ds");
    }

    @Test
    void localServersNeedNoKey() {
        server.fixture("text.sse");

        var message = provider.stream(model("llama-cpp", false), hello(), StreamOptions.defaults()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(server.lastRequest().header("authorization")).isNull();
    }

    @Test
    void remoteServersNeedAKey() {
        var remote = model("openai", false).withBaseUrl("https://api.openai.com/v1");

        var message = provider.stream(remote, hello(), StreamOptions.defaults()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("OPENAI_API_KEY");
    }

    @Test
    void cancellingMidStreamAborts() {
        var release = new CountDownLatch(1);
        server.stalled("""
                data: {"id":"c","choices":[{"index":0,"delta":{"content":"Hel"},"finish_reason":null}]}

                """, release);
        var cancel = CancellationToken.create();
        var events = new ArrayList<AssistantEvent>();

        try (var stream = provider.stream(model("openai", false), hello(), withKey().withCancel(cancel))) {
            for (AssistantEvent event : stream) {
                events.add(event);
                if (event instanceof AssistantEvent.TextDelta) {
                    cancel.cancel();
                }
            }
        } finally {
            release.countDown();
        }

        assertThat(events.getLast().partial().stopReason()).isEqualTo(StopReason.ABORTED);
        assertThat(events.getLast().partial().text()).isEqualTo("Hel");
    }

    @Test
    void aTrailingSlashInTheBaseUrlIsAccepted() {
        server.fixture("text.sse");

        provider.stream(model("openai", false).withBaseUrl(server.baseUrl() + "/v1/"), hello(), withKey()).result();

        assertThat(server.lastRequest().path()).isEqualTo("/v1/chat/completions");
    }

    @Test
    void nullErrorsAndUnknownFieldsInChunksAreIgnored() {
        server.status(200, """
                data: {"id":"c","error":null,"x_extra":{"a":1},"choices":[{"index":0,"delta":{"content":"Hi"}}]}

                data: {"id":"c","error":null,"choices":[{"index":0,"delta":{},"finish_reason":"stop",\
                "usage":{"prompt_tokens":10,"completion_tokens":2,"cached_tokens":4}}]}

                data: [DONE]

                """, Map.of("content-type", "text/event-stream"));

        var message = provider.stream(model("moonshot", false), hello(), withKey()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.STOP);
        assertThat(message.text()).isEqualTo("Hi");
        assertThat(message.usage().input()).isEqualTo(6);
        assertThat(message.usage().cacheRead()).isEqualTo(4);
    }

    @Test
    void ownHeadersReplaceTheDefaults() {
        server.fixture("text.sse");
        var options = withKey().withHeaders(Map.of("authorization", "Token t", "x-extra", "1"));

        provider.stream(model("openai", false), hello(), options).result();

        assertThat(server.lastRequest().header("authorization")).isEqualTo("Token t");
        assertThat(server.lastRequest().header("x-extra")).isEqualTo("1");
    }

    @Test
    void localHosts() {
        assertThat(OpenAiCompletionsProvider.isLocal(URI.create("http://localhost:8080/v1"))).isTrue();
        assertThat(OpenAiCompletionsProvider.isLocal(URI.create("http://[::1]:8080/v1"))).isTrue();
        assertThat(OpenAiCompletionsProvider.isLocal(URI.create("https://api.deepseek.com"))).isFalse();
    }

    @Test
    void anErrorEndsTheStream() {
        var broken = new OpenAiCompletionsProvider(CLIENT, name -> {
            throw new AssertionError("broken setup");
        });

        var message = broken.stream(model("openai", false), hello(), StreamOptions.defaults()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("broken setup");
    }
}
