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
import com.goodspb.piji.ai.ModelCompat;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.RetryPolicy;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Instant;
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
class GoogleProviderTest {

    private static final ModelCost PRICES = new ModelCost(4, 20, 0.2, 0);
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final String SIGNATURE = "Q2lRQmZ3PT0=";

    private FakeServer server;
    private GoogleProvider provider;
    private Model model;

    @BeforeEach
    void setUp() throws IOException {
        server = new FakeServer("google");
        provider = new GoogleProvider(CLIENT, name -> null);
        model = model(server.baseUrl() + "/v1beta");
    }

    private static Model model(String baseUrl) {
        return new Model("gemini-4-test", "Test", "google", Api.GOOGLE_GENERATIVE_AI, baseUrl, true,
                Set.of(InputType.TEXT, InputType.IMAGE), 1_048_576, 32_768, PRICES, Map.of(),
                ModelCompat.DEFAULT, List.of(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH));
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private static StreamOptions options() {
        return StreamOptions.defaults().withApiKey("g-test").withThinking(ThinkingLevel.MEDIUM);
    }

    private static Context hello() {
        return Context.of("You are terse.", List.of(), List.of(UserMessage.of("Read a.txt")));
    }

    private static List<AssistantEvent> drain(AssistantEventStream stream) {
        var events = new ArrayList<AssistantEvent>();
        try (stream) {
            stream.forEach(events::add);
        }
        return events;
    }

    @Test
    void streamsThoughtsTextAndAToolCall() {
        server.fixture("thinking-tool-call.sse");

        var events = drain(provider.stream(model, hello(), options()));

        assertThat(events.stream().map(e -> e.getClass().getSimpleName())).containsExactly(
                "Start",
                "ThinkingStart", "ThinkingDelta", "ThinkingEnd",
                "TextStart", "TextDelta", "TextEnd",
                "ToolCallStart", "ToolCallDelta", "ToolCallEnd",
                "Done");
        AssistantMessage message = events.getLast().partial();
        assertThat(message.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(message.api()).isEqualTo(Api.GOOGLE_GENERATIVE_AI);
        assertThat(message.content().get(0)).isEqualTo(new ThinkingContent("The user wants a file read.", null, false));
        assertThat(message.content().get(1)).isEqualTo(new TextContent("Reading it."));
        assertThat(message.toolCalls().getFirst().id()).isEqualTo("call_1");
        assertThat(message.toolCalls().getFirst().thoughtSignature()).isEqualTo(SIGNATURE);
        assertThat(message.usage().input()).isEqualTo(100);
        assertThat(message.usage().cacheRead()).isEqualTo(2000);
        assertThat(message.usage().output()).isEqualTo(40);
    }

    @Test
    void sendsTheRequestToStreamGenerateContent() {
        server.fixture("thinking-tool-call.sse");

        drain(provider.stream(model, hello(), options()));

        var request = server.lastRequest();
        assertThat(request.path()).isEqualTo("/v1beta/models/gemini-4-test:streamGenerateContent?alt=sse");
        assertThat(request.header("x-goog-api-key")).isEqualTo("g-test");
        assertThat(request.body().at("/systemInstruction/parts/0/text").asString()).isEqualTo("You are terse.");
        assertThat(request.body().at("/generationConfig/thinkingConfig/thinkingLevel").asString())
                .isEqualTo("MEDIUM");
    }

    @Test
    void theNextRequestReplaysTheSignature() {
        server.fixture("thinking-tool-call.sse");
        AssistantMessage turn = provider.stream(model, hello(), options()).result();
        var result = new ToolResultMessage("call_1", "read", List.of(new TextContent("hello")), null, false,
                Instant.EPOCH);

        server.fixture("thinking-tool-call.sse");
        drain(provider.stream(model, Context.of("You are terse.", List.of(),
                List.of(UserMessage.of("Read a.txt"), turn, result)), options()));

        var contents = server.lastRequest().body().path("contents");
        var parts = contents.get(1).path("parts");
        assertThat(contents.get(1).path("role").asString()).isEqualTo("model");
        assertThat(parts.get(0).path("thought").asBoolean()).isTrue();
        assertThat(parts.get(2).at("/functionCall/id").asString()).isEqualTo("call_1");
        assertThat(parts.get(2).path("thoughtSignature").asString()).isEqualTo(SIGNATURE);
        assertThat(contents.get(2).at("/parts/0/functionResponse/response/output").asString()).isEqualTo("hello");
    }

    @Test
    void thinkingOffBecomesTheLowestLevel() {
        server.fixture("thinking-tool-call.sse");

        drain(provider.stream(model, hello(), options().withThinking(ThinkingLevel.OFF)));

        assertThat(server.lastRequest().body().at("/generationConfig/thinkingConfig/thinkingLevel").asString())
                .isEqualTo("LOW");
    }

    @Test
    void aSafetyStopIsAnError() {
        server.fixture("safety.sse");

        var message = provider.stream(model, hello(), options()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).isEqualTo("Provider stopped with: SAFETY");
    }

    @Test
    void httpErrorCarriesTheProviderMessage() {
        server.status(400, """
                {"error":{"code":400,"message":"API key not valid.","status":"INVALID_ARGUMENT"}}""", Map.of());

        var message = provider.stream(model, hello(), options().withRetry(RetryPolicy.NONE)).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("Google API error 400").contains("API key not valid.");
    }

    @Test
    void aKeyIsRequired() {
        var message = provider.stream(model, hello(), StreamOptions.defaults()).result();

        assertThat(message.errorMessage()).contains("GEMINI_API_KEY");
        assertThat(server.requests()).isEmpty();
    }

    @Test
    void aTrailingSlashInTheBaseUrlIsDropped() {
        server.fixture("thinking-tool-call.sse");

        provider.stream(model(server.baseUrl() + "/v1beta/"), hello(), options()).result();

        assertThat(server.lastRequest().path()).isEqualTo(
                "/v1beta/models/gemini-4-test:streamGenerateContent?alt=sse");
    }

    @Test
    void ownHeadersReplaceTheDefaults() {
        server.fixture("thinking-tool-call.sse");
        var options = options().withHeaders(Map.of("X-Goog-Api-Key", "other", "x-extra", "1"));

        provider.stream(model, hello(), options).result();

        assertThat(server.lastRequest().header("x-goog-api-key")).isEqualTo("other");
        assertThat(server.lastRequest().header("x-extra")).isEqualTo("1");
    }

    @Test
    void anErrorInTheStreamEndsIt() {
        server.status(200, """
                data: {"candidates":[{"content":{"parts":[{"text":"Hi"}]}}]}

                data: {"error":{"code":503,"message":"The model is overloaded.","status":"UNAVAILABLE"}}

                """, Map.of("content-type", "text/event-stream"));

        var message = provider.stream(model, hello(), options()).result();

        assertThat(message.text()).isEqualTo("Hi");
        assertThat(message.errorMessage()).isEqualTo("Google API error 503 UNAVAILABLE: The model is overloaded.");
    }

    @Test
    void anUnreadableChunkIsAnError() {
        server.status(200, "data: {oops\n\n", Map.of("content-type", "text/event-stream"));

        var message = provider.stream(model, hello(), options()).result();

        assertThat(message.errorMessage()).startsWith("Could not read the Google response: ");
    }

    @Test
    void stoppingEarlySendsNoFurtherRequest() {
        server.status(200, """
                data: {"candidates":[{"content":{"parts":[{"text":"Hi"}]},"finishReason":"CONTINUATION",                "continuationToken":"dG9r"}]}

                """, Map.of("content-type", "text/event-stream"));

        var message = provider.stream(model, hello(), options()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.LENGTH);
        assertThat(server.requests()).hasSize(1);
    }

    @Test
    void anErrorEndsTheStream() {
        var broken = new GoogleProvider(CLIENT, name -> {
            throw new AssertionError("broken setup");
        });

        var message = broken.stream(model, hello(), StreamOptions.defaults()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("broken setup");
    }

    @Test
    void cancellingMidStreamAborts() {
        var release = new CountDownLatch(1);
        server.stalled("""
                data: {"candidates":[{"content":{"parts":[{"text":"Hel"}]}}]}

                """, release);
        var cancel = CancellationToken.create();
        var events = new ArrayList<AssistantEvent>();

        try (var stream = provider.stream(model, hello(), options().withCancel(cancel))) {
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
}
