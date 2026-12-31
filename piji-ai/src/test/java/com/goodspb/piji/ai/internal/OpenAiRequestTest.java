package com.goodspb.piji.ai.internal;

import static com.goodspb.piji.ai.internal.AnthropicRequestTest.json;
import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.Api;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.InputType;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCompat;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.ai.internal.OpenAiCompat.ThinkingFormat;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

class OpenAiRequestTest {

    static Model model(String provider, String baseUrl, boolean reasoning, InputType... input) {
        return new Model(provider + "-model", "M", provider, Api.OPENAI_COMPLETIONS, baseUrl, reasoning,
                Set.of(input.length == 0 ? new InputType[] {InputType.TEXT, InputType.IMAGE} : input), 128_000, 8192,
                ModelCost.FREE, Map.of());
    }

    static final Model OPENAI = model("openai", "https://api.openai.com/v1", false);
    static final Model OPENAI_REASONING = model("openai", "https://api.openai.com/v1", true);
    static final Model DEEPSEEK = model("deepseek", "https://api.deepseek.com", true);

    static AssistantMessage assistant(Model model, AssistantContent... content) {
        return new AssistantMessage(List.of(content), Api.OPENAI_COMPLETIONS, model.provider(), model.id(),
                Usage.EMPTY, StopReason.TOOL_USE, null, Instant.EPOCH);
    }

    static ToolResultMessage result(String id, UserContent... content) {
        return new ToolResultMessage(id, "read", List.of(content), null, false, Instant.EPOCH);
    }

    /** The JSON the SDK sends for a request; it adds {@code stream} itself. */
    static ObjectNode body(Model model, Context context, StreamOptions options) {
        return json(AnthropicRequestTest.sdkJson(OpenAiRequest.build(model, context, options, null)._body()));
    }

    static ObjectNode build(Model model, List<? extends Message> messages) {
        return body(model, new Context(List.copyOf(messages)), StreamOptions.defaults());
    }

    @Nested
    class Compat {

        @Test
        void openAi() {
            assertThat(OpenAiCompat.detect(OPENAI)).isEqualTo(new OpenAiCompat(
                    "max_completion_tokens", true, true, true, ThinkingFormat.OPENAI, false));
        }

        @Test
        void deepSeek() {
            assertThat(OpenAiCompat.detect(DEEPSEEK)).isEqualTo(new OpenAiCompat(
                    "max_tokens", false, false, true, ThinkingFormat.DEEPSEEK, true));
        }

        @Test
        void moonshotQwenOpenRouterAndLocal() {
            var moonshot = OpenAiCompat.detect(model("moonshot", "https://api.moonshot.cn/v1", true));
            assertThat(moonshot.maxTokensField()).isEqualTo("max_tokens");
            assertThat(moonshot.supportsReasoningEffort()).isFalse();
            assertThat(OpenAiCompat.detect(model("dashscope", "https://dashscope.aliyuncs.com/compatible-mode/v1", true))
                    .thinkingFormat()).isEqualTo(ThinkingFormat.QWEN);
            assertThat(OpenAiCompat.detect(model("openrouter", "https://openrouter.ai/api/v1", true))
                    .thinkingFormat()).isEqualTo(ThinkingFormat.OPENROUTER);
            var local = OpenAiCompat.detect(model("llama-cpp", "http://localhost:8080/v1", false));
            assertThat(local.supportsDeveloperRole()).isFalse();
            assertThat(local.maxTokensField()).isEqualTo("max_completion_tokens");
        }

        @Test
        void detectionAlsoUsesTheBaseUrl() {
            assertThat(OpenAiCompat.detect(model("proxy", "https://api.deepseek.com/v1", true)).thinkingFormat())
                    .isEqualTo(ThinkingFormat.DEEPSEEK);
        }
    }

    @Nested
    class Body {

        @Test
        void basicFields() {
            var body = body(OPENAI, Context.of("Be terse.", List.of(), List.of(UserMessage.of("Hi"))),
                    StreamOptions.defaults().withTemperature(0.3).withMaxTokens(500));

            assertThat(body).isEqualTo(Json.MAPPER.readTree("""
                    {"model":"openai-model",
                     "messages":[{"role":"system","content":"Be terse."},{"role":"user","content":"Hi"}],
                     "stream_options":{"include_usage":true},"store":false,
                     "max_completion_tokens":500,"temperature":0.3}"""));
        }

        @Test
        void maxTokensDefaultsToTheModelAndUsesTheDetectedField() {
            var body = build(DEEPSEEK, List.of(UserMessage.of("Hi")));

            assertThat(body.path("max_tokens").asInt()).isEqualTo(8192);
            assertThat(body.has("max_completion_tokens")).isFalse();
            assertThat(body.has("store")).isFalse();
        }

        @Test
        void reasoningModelsOnOpenAiGetADeveloperMessage() {
            var body = body(OPENAI_REASONING,
                    Context.of("Rules.", List.of(), List.of(UserMessage.of("Hi"))), StreamOptions.defaults());

            assertThat(body.at("/messages/0/role").asString()).isEqualTo("developer");
        }

        @Test
        void toolsAreFunctionsWithTheirSchema() {
            var tool = new Tool("read", "Reads a file", json("""
                    {"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""));

            var body = body(OPENAI, Context.of(null, List.of(tool), List.of(UserMessage.of("Hi"))),
                    StreamOptions.defaults());

            assertThat(body.get("tools")).isEqualTo(Json.MAPPER.readTree("""
                    [{"type":"function","function":{"name":"read","description":"Reads a file",
                      "parameters":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}}]"""));
        }
    }

    @Nested
    class Thinking {

        private ObjectNode build(Model model, ThinkingLevel level) {
            return body(model, new Context(List.of(UserMessage.of("Hi"))),
                    StreamOptions.defaults().withThinking(level));
        }

        @Test
        void openAiSendsEffortOnlyWhenOn() {
            assertThat(build(OPENAI_REASONING, ThinkingLevel.MEDIUM).path("reasoning_effort").asString())
                    .isEqualTo("medium");
            assertThat(build(OPENAI_REASONING, ThinkingLevel.OFF).has("reasoning_effort")).isFalse();
            assertThat(build(OPENAI, ThinkingLevel.HIGH).has("reasoning_effort")).isFalse();
        }

        @Test
        void openAiSendsTheOffEffortWhenTheModelHasOne() {
            var luna = OPENAI_REASONING.withCompat(ModelCompat.DEFAULT.withReasoningEffortOff("none"));
            assertThat(build(luna, ThinkingLevel.OFF).path("reasoning_effort").asString()).isEqualTo("none");
            assertThat(build(luna, ThinkingLevel.LOW).path("reasoning_effort").asString()).isEqualTo("low");
        }

        @Test
        void deepSeekSwitchesThinking() {
            var on = build(DEEPSEEK, ThinkingLevel.MAX);
            assertThat(on.at("/thinking/type").asString()).isEqualTo("enabled");
            assertThat(on.path("reasoning_effort").asString()).isEqualTo("high");
            var off = build(DEEPSEEK, ThinkingLevel.OFF);
            assertThat(off.at("/thinking/type").asString()).isEqualTo("disabled");
            assertThat(off.has("reasoning_effort")).isFalse();
        }

        @Test
        void qwenAndOpenRouter() {
            var qwen = model("dashscope", "https://dashscope.aliyuncs.com/compatible-mode/v1", true);
            assertThat(build(qwen, ThinkingLevel.LOW).path("enable_thinking").asBoolean()).isTrue();
            assertThat(build(qwen, ThinkingLevel.OFF).path("enable_thinking").asBoolean()).isFalse();

            var router = model("openrouter", "https://openrouter.ai/api/v1", true);
            assertThat(build(router, ThinkingLevel.LOW).at("/reasoning/effort").asString()).isEqualTo("low");
            assertThat(build(router, ThinkingLevel.OFF).at("/reasoning/effort").asString()).isEqualTo("none");
        }
    }

    @Nested
    class Messages {

        @Test
        void userImagesBecomeDataUrlParts() {
            var user = new UserMessage(List.of(new TextContent("Look"), new ImageContent("image/png", "AAAA")),
                    Instant.EPOCH);

            assertThat(build(OPENAI, List.of(user)).at("/messages/0")).isEqualTo(Json.MAPPER.readTree("""
                    {"role":"user","content":[{"type":"text","text":"Look"},
                      {"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}]}"""));
        }

        @Test
        void textOnlyUserContentIsOneString() {
            var user = new UserMessage(List.of(new TextContent("a"), new TextContent(""), new TextContent("b")),
                    Instant.EPOCH);

            assertThat(build(OPENAI, List.of(user)).at("/messages/0/content").asString()).isEqualTo("a\nb");
        }

        @Test
        void assistantToolCallsAndResults() {
            var call = ToolCall.of("call_1", "read", json("{\"path\":\"a\"}"));
            var body = build(OPENAI, List.of(
                    UserMessage.of("Hi"),
                    assistant(OPENAI, new TextContent("Reading."), call),
                    result("call_1", new TextContent("contents"))));

            assertThat(body.at("/messages/1")).isEqualTo(Json.MAPPER.readTree("""
                    {"role":"assistant","content":"Reading.","tool_calls":[
                      {"id":"call_1","type":"function","function":{"name":"read","arguments":"{\\"path\\":\\"a\\"}"}}]}"""));
            assertThat(body.at("/messages/2")).isEqualTo(Json.MAPPER.readTree("""
                    {"role":"tool","content":"contents","tool_call_id":"call_1"}"""));
        }

        @Test
        void assistantWithOnlyToolCallsHasNullContent() {
            var body = build(OPENAI, List.of(UserMessage.of("Hi"),
                    assistant(OPENAI, ToolCall.of("c", "read", json("{}"))), result("c", new TextContent("x"))));

            assertThat(body.at("/messages/1/content").isNull()).isTrue();
        }

        @Test
        void emptyAssistantMessagesAreSkipped() {
            var body = build(OPENAI, List.of(UserMessage.of("Hi"), assistant(OPENAI, new TextContent(" ")),
                    UserMessage.of("Again")));

            assertThat(body.get("messages")).hasSize(2);
        }

        @Test
        void thinkingGoesBackInItsFieldToTheSameModel() {
            var body = build(DEEPSEEK, List.of(UserMessage.of("Hi"),
                    assistant(DEEPSEEK, ThinkingContent.of("plan", "reasoning_content"), new TextContent("Ok")),
                    UserMessage.of("More")));

            assertThat(body.at("/messages/1/reasoning_content").asString()).isEqualTo("plan");
        }

        @Test
        void deepSeekAssistantMessagesAlwaysCarryReasoningContent() {
            var other = model("openai", "https://api.openai.com/v1", true);
            var body = build(DEEPSEEK, List.of(UserMessage.of("Hi"),
                    assistant(other, ThinkingContent.of("foreign plan", "reasoning"), new TextContent("Ok")),
                    UserMessage.of("More")));

            assertThat(body.at("/messages/1/reasoning_content").asString()).isEmpty();
            assertThat(body.at("/messages/1").has("reasoning")).isFalse();
        }

        @Test
        void toolResultImagesFollowInAUserMessage() {
            var body = build(OPENAI, List.of(UserMessage.of("Hi"),
                    assistant(OPENAI, ToolCall.of("a", "read", json("{}")), ToolCall.of("b", "read", json("{}"))),
                    result("a", new ImageContent("image/png", "AAAA")),
                    result("b")));

            assertThat(body.at("/messages/2/content").asString()).isEqualTo(OpenAiRequest.IMAGE_ONLY_RESULT);
            assertThat(body.at("/messages/3/content").asString()).isEqualTo(OpenAiRequest.EMPTY_RESULT);
            assertThat(body.at("/messages/4/role").asString()).isEqualTo("user");
            assertThat(body.at("/messages/4/content/0/text").asString()).isEqualTo(OpenAiRequest.TOOL_IMAGES_TEXT);
            assertThat(body.at("/messages/4/content/1/type").asString()).isEqualTo("image_url");
        }
    }

    @Test
    void toolCallIdNormalization() {
        assertThat(OpenAiRequest.normalizeToolCallId("call_1")).isEqualTo("call_1");
        assertThat(OpenAiRequest.normalizeToolCallId("x".repeat(50))).hasSize(40);
        assertThat(OpenAiRequest.normalizeToolCallId("call_1|fc_2")).isEqualTo("call_1_fc_2");
        String longId = "call_abc|" + "+/=".repeat(150);
        String normalized = OpenAiRequest.normalizeToolCallId(longId);
        assertThat(normalized).hasSizeLessThanOrEqualTo(40).startsWith("call_abc_").matches("[a-zA-Z0-9_-]+");
        assertThat(OpenAiRequest.normalizeToolCallId(longId)).isEqualTo(normalized);
    }
}
