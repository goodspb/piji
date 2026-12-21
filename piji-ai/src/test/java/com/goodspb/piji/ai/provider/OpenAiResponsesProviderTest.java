package com.goodspb.piji.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantEvent;
import com.goodspb.piji.ai.AssistantEventStream;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.RetryPolicy;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserMessage;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class OpenAiResponsesProviderTest {

    private static final ModelCost PRICES = new ModelCost(2, 8, 0.5, 0);
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private FakeServer server;
    private OpenAiResponsesProvider provider;
    private Model model;

    @BeforeEach
    void setUp() throws IOException {
        server = new FakeServer("openai-responses");
        provider = new OpenAiResponsesProvider(CLIENT, name -> null);
        model = new Model("gpt-test", "Test", "openai", Api.OPENAI_RESPONSES, server.baseUrl() + "/v1", true,
                Set.of(InputType.TEXT, InputType.IMAGE), 400_000, 128_000, PRICES, Map.of());
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    private static StreamOptions options() {
        return StreamOptions.defaults().withApiKey("sk-test").withThinking(ThinkingLevel.MEDIUM);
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
    void streamsReasoningTextAndAToolCall() {
        server.fixture("reasoning-tool-call.sse");

        var events = drain(provider.stream(model, hello(), options()));

        assertThat(events.stream().map(e -> e.getClass().getSimpleName())).containsExactly(
                "Start",
                "ThinkingStart", "ThinkingDelta", "ThinkingEnd",
                "TextStart", "TextDelta", "TextEnd",
                "ToolCallStart", "ToolCallDelta", "ToolCallDelta", "ToolCallEnd",
                "Done");
        AssistantMessage message = events.getLast().partial();
        assertThat(message.stopReason()).isEqualTo(StopReason.TOOL_USE);
        assertThat(message.api()).isEqualTo(Api.OPENAI_RESPONSES);
        assertThat(message.content().get(1)).isEqualTo(new TextContent("Reading it.",
                "{\"v\":1,\"id\":\"msg_1\",\"phase\":\"commentary\"}"));
        assertThat(message.toolCalls()).extracting(ToolCall::id).containsExactly("call_1|fc_1");
        assertThat(message.usage().input()).isEqualTo(100);
        assertThat(message.usage().cacheRead()).isEqualTo(2000);
        assertThat(message.usage().output()).isEqualTo(40);
    }

    @Test
    void sendsTheRequestToResponsesWithReasoning() {
        server.fixture("reasoning-tool-call.sse");

        drain(provider.stream(model, hello(), options()));

        var request = server.lastRequest();
        assertThat(request.path()).isEqualTo("/v1/responses");
        assertThat(request.header("authorization")).isEqualTo("Bearer sk-test");
        assertThat(request.body().path("store").asBoolean(true)).isFalse();
        assertThat(request.body().at("/reasoning/effort").asString()).isEqualTo("medium");
        assertThat(request.body().at("/input/0/role").asString()).isEqualTo("developer");
    }

    @Test
    void theNextRequestReplaysTheTurn() {
        server.fixture("reasoning-tool-call.sse");
        AssistantMessage turn = provider.stream(model, hello(), options()).result();
        var result = new ToolResultMessage("call_1|fc_1", "read", List.of(new TextContent("hello")), null, false,
                Instant.EPOCH);

        server.fixture("reasoning-tool-call.sse");
        drain(provider.stream(model, Context.of("You are terse.", List.of(),
                List.of(UserMessage.of("Read a.txt"), turn, result)), options()));

        var input = server.lastRequest().body().path("input");
        assertThat(input.get(2).path("type").asString()).isEqualTo("reasoning");
        assertThat(input.get(2).path("encrypted_content").asString()).isEqualTo("gAAAA-enc");
        assertThat(input.get(3).path("id").asString()).isEqualTo("msg_1");
        assertThat(input.get(3).path("phase").asString()).isEqualTo("commentary");
        assertThat(input.get(4).path("id").asString()).isEqualTo("fc_1");
        assertThat(input.get(4).path("call_id").asString()).isEqualTo("call_1");
        assertThat(input.get(5).path("type").asString()).isEqualTo("function_call_output");
    }

    @Test
    void aFailedResponseIsAnError() {
        server.fixture("failed.sse");

        var message = provider.stream(model, hello(), options()).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("server_error: The server had an error");
    }

    @Test
    void httpErrorCarriesTheProviderMessage() {
        server.status(400, """
                {"error":{"message":"Unsupported parameter","type":"invalid_request_error"}}""", Map.of());

        var message = provider.stream(model, hello(), options().withRetry(RetryPolicy.NONE)).result();

        assertThat(message.stopReason()).isEqualTo(StopReason.ERROR);
        assertThat(message.errorMessage()).contains("OpenAI Responses API error 400").contains("Unsupported parameter");
    }

    @Test
    void remoteServersNeedAKey() {
        var remote = model.withBaseUrl("https://api.openai.com/v1");

        var message = provider.stream(remote, hello(), StreamOptions.defaults()).result();

        assertThat(message.errorMessage()).contains("OPENAI_API_KEY");
    }

    @Test
    void urlHelper() {
        assertThat(OpenAiResponsesProvider.responsesUri("https://api.openai.com/v1/"))
                .hasToString("https://api.openai.com/v1/responses");
    }
}
