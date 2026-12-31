package com.goodspb.piji.ai.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.anthropic.core.ObjectMappers;
import com.fasterxml.jackson.core.JsonProcessingException;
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
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class AnthropicRequestTest {

    static final Model MODEL = new Model(
            "claude-test", "Claude Test", "anthropic", Api.ANTHROPIC_MESSAGES, "https://api.anthropic.com", true,
            Set.of(InputType.TEXT, InputType.IMAGE), 200_000, 32_000, ModelCost.FREE, Map.of());

    static final StreamOptions OPTIONS = StreamOptions.defaults();

    static ObjectNode json(String text) {
        return (ObjectNode) Json.MAPPER.readTree(text);
    }

    static Tool tool(String name) {
        return new Tool(name, "Does " + name, json("""
                {"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""));
    }

    static AssistantMessage assistant(StopReason reason, AssistantContent... content) {
        return assistantFrom("anthropic", "claude-test", reason, content);
    }

    static AssistantMessage assistantFrom(String provider, String model, StopReason reason, AssistantContent... content) {
        return new AssistantMessage(List.of(content), Api.ANTHROPIC_MESSAGES, provider, model, Usage.EMPTY, reason,
                null, Instant.EPOCH);
    }

    static ToolResultMessage result(String id, boolean isError, UserContent... content) {
        return new ToolResultMessage(id, "read", List.of(content), null, isError, Instant.EPOCH);
    }

    /** The JSON the SDK sends for a request. */
    static ObjectNode body(Model model, Context context, StreamOptions options) {
        return json(sdkJson(AnthropicRequest.build(model, context, options, "key")._body()));
    }

    static String sdkJson(Object value) {
        try {
            return ObjectMappers.jsonMapper().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new AssertionError(e);
        }
    }

    static List<String> betas(StreamOptions options, Model model) {
        return AnthropicRequest.build(model, new Context(List.of(UserMessage.of("Hi"))), options, "key")
                ._headers().values("anthropic-beta");
    }

    static ObjectNode build(List<? extends Message> messages) {
        return body(MODEL, new Context(List.copyOf(messages)), OPTIONS);
    }

    @Nested
    class SystemAndCaching {

        @Test
        void systemPromptIsCachedTextBlock() {
            var body = body(MODEL, Context.of("Be terse.", List.of(), List.of(UserMessage.of("Hi"))), OPTIONS);

            assertThat(body.get("system")).isEqualTo(Json.MAPPER.readTree("""
                    [{"type":"text","text":"Be terse.","cache_control":{"type":"ephemeral"}}]"""));
        }

        @Test
        void noSystemFieldWithoutAPrompt() {
            assertThat(build(List.of(UserMessage.of("Hi"))).has("system")).isFalse();
        }

        @Test
        void laterSystemMessagesAreMergedIntoTheLeadingOne() {
            var sections = new LinkedHashMap<String, String>();
            sections.put("env", "cwd: /tmp");
            var body = build(List.of(
                    SystemMessage.of("Base."),
                    UserMessage.of("Hi"),
                    new SystemMessage("", sections, List.of(), List.of(), Instant.EPOCH),
                    UserMessage.of("Again")));

            assertThat(body.at("/system/0/text").asString()).isEqualTo("Base.\n\ncwd: /tmp");
            assertThat(body.get("messages")).hasSize(2);
        }

        @Test
        void lastUserMessageGetsACacheBreakpoint() {
            var body = build(List.of(UserMessage.of("First"), assistant(StopReason.STOP, new TextContent("Ok")),
                    UserMessage.of("Second")));

            assertThat(body.at("/messages/0/content/0").has("cache_control")).isFalse();
            assertThat(body.at("/messages/2/content/0/cache_control/type").asString()).isEqualTo("ephemeral");
        }

        @Test
        void trailingAssistantMessageGetsNoBreakpoint() {
            var body = build(List.of(UserMessage.of("Hi"), assistant(StopReason.STOP, new TextContent("Ok"))));

            assertThat(body.at("/messages/1/content/0").has("cache_control")).isFalse();
        }
    }

    @Nested
    class Tools {

        @Test
        void toolsBecomeObjectSchemasWithTheLastCached() {
            var body = body(
                    MODEL, Context.of(null, List.of(tool("read"), tool("write")), List.of(UserMessage.of("Hi"))),
                    OPTIONS);

            JsonNode tools = body.get("tools");
            assertThat(tools).hasSize(2);
            assertThat(tools.get(0).path("name").asString()).isEqualTo("read");
            assertThat(tools.get(0).path("description").asString()).isEqualTo("Does read");
            assertThat(tools.get(0).get("input_schema")).isEqualTo(Json.MAPPER.readTree("""
                    {"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""));
            assertThat(tools.get(0).has("cache_control")).isFalse();
            assertThat(tools.get(1).has("cache_control")).isTrue();
        }

        @Test
        void rootCombinatorsAreLeftOutAndMissingPartsDefaulted() {
            var weird = new Tool("odd", "Odd", json("""
                    {"anyOf":[{"type":"object"}],"additionalProperties":false}"""));
            var body = body(MODEL, Context.of(null, List.of(weird), List.of(UserMessage.of("Hi"))), OPTIONS);

            assertThat(body.at("/tools/0/input_schema")).isEqualTo(Json.MAPPER.readTree("""
                    {"type":"object","properties":{},"required":[],"additionalProperties":false}"""));
        }

        @Test
        void noToolsFieldWithoutTools() {
            assertThat(build(List.of(UserMessage.of("Hi"))).has("tools")).isFalse();
        }
    }

    @Nested
    class Messages {

        @Test
        void userImagesBecomeBase64BlocksAndBlankTextIsDropped() {
            var user = new UserMessage(
                    List.of(new TextContent("  "), new TextContent("Look"), new ImageContent("image/png", "AAAA")),
                    Instant.EPOCH);

            var content = build(List.of(user)).at("/messages/0/content");

            assertThat(content).hasSize(2);
            assertThat(content.get(1)).isEqualTo(Json.MAPPER.readTree("""
                    {"type":"image","source":{"type":"base64","media_type":"image/png","data":"AAAA"},
                     "cache_control":{"type":"ephemeral"}}"""));
        }

        @Test
        void emptyUserMessagesAreSkipped() {
            var empty = new UserMessage(List.of(new TextContent(" ")), Instant.EPOCH);

            assertThat(build(List.of(empty, UserMessage.of("Hi"))).get("messages")).hasSize(1);
        }

        @Test
        void imagesAreReplacedForModelsWithoutImageInput() {
            var textOnly = new Model("t", "T", "anthropic", Api.ANTHROPIC_MESSAGES, "x", false, Set.of(InputType.TEXT),
                    1000, 100, ModelCost.FREE, Map.of());
            var user = new UserMessage(List.of(new ImageContent("image/png", "A"), new ImageContent("image/png", "B")),
                    Instant.EPOCH);

            var body = body(textOnly, new Context(List.of(user)), OPTIONS);

            assertThat(body.at("/messages/0/content")).hasSize(1);
            assertThat(body.at("/messages/0/content/0/text").asString()).isEqualTo(MessageTransform.USER_IMAGE_PLACEHOLDER);
        }

        @Test
        void assistantBlocksKeepSignedThinkingAndToolUse() {
            var call = ToolCall.of("toolu_1", "read", json("{\"path\":\"a\"}"));
            var body = build(List.of(
                    UserMessage.of("Hi"),
                    assistant(StopReason.TOOL_USE,
                            ThinkingContent.of("Hmm", "sig"),
                            new ThinkingContent("", "opaque", true),
                            ThinkingContent.of("unsigned", null),
                            new TextContent(" "),
                            call),
                    result("toolu_1", false, new TextContent("file"))));

            assertThat(body.at("/messages/1/content")).isEqualTo(Json.MAPPER.readTree("""
                    [{"type":"thinking","thinking":"Hmm","signature":"sig"},
                     {"type":"redacted_thinking","data":"opaque"},
                     {"type":"text","text":"unsigned"},
                     {"type":"tool_use","id":"toolu_1","name":"read","input":{"path":"a"}}]"""));
        }

        @Test
        void consecutiveToolResultsShareOneUserMessage() {
            var body = build(List.of(
                    UserMessage.of("Hi"),
                    assistant(StopReason.TOOL_USE,
                            ToolCall.of("a", "read", json("{}")), ToolCall.of("b", "read", json("{}"))),
                    result("a", false, new TextContent("one"), new TextContent("two")),
                    result("b", true, new TextContent("boom"))));

            assertThat(body.get("messages")).hasSize(3);
            assertThat(body.at("/messages/2")).isEqualTo(Json.MAPPER.readTree("""
                    {"role":"user","content":[
                      {"type":"tool_result","tool_use_id":"a","content":"one\\ntwo","is_error":false},
                      {"type":"tool_result","tool_use_id":"b","content":"boom","is_error":true,
                       "cache_control":{"type":"ephemeral"}}]}"""));
        }

        @Test
        void imageOnlyToolResultGetsPlaceholderText() {
            var body = build(List.of(
                    UserMessage.of("Hi"),
                    assistant(StopReason.TOOL_USE, ToolCall.of("a", "read", json("{}"))),
                    result("a", false, new ImageContent("image/png", "AAAA"))));

            var content = body.at("/messages/2/content/0/content");
            assertThat(content.get(0).path("text").asString()).isEqualTo(AnthropicRequest.IMAGE_ONLY_TEXT);
            assertThat(content.get(1).path("type").asString()).isEqualTo("image");
        }

        @Test
        void errorResultImagesMoveAfterAllResults() {
            var body = build(List.of(
                    UserMessage.of("Hi"),
                    assistant(StopReason.TOOL_USE,
                            ToolCall.of("a", "read", json("{}")), ToolCall.of("b", "read", json("{}"))),
                    result("a", true, new TextContent("failed"), new ImageContent("image/png", "AAAA")),
                    result("b", false, new TextContent("ok"))));

            var content = body.at("/messages/2/content");
            assertThat(content).hasSize(4);
            assertThat(content.get(0).path("content").asString())
                    .isEqualTo("failed\n" + MessageTransform.ERROR_TOOL_IMAGE_PLACEHOLDER);
            assertThat(content.get(1).path("tool_use_id").asString()).isEqualTo("b");
            assertThat(content.get(2).path("text").asString())
                    .isEqualTo("Images from the error result of tool call a (read):");
            assertThat(content.get(3).path("type").asString()).isEqualTo("image");
        }

        @Test
        void foreignToolCallIdsAreNormalizedInCallsAndResults() {
            String longId = "call_abc|" + "x".repeat(80);
            var body = build(List.of(
                    UserMessage.of("Hi"),
                    assistantFrom("openai", "gpt-test", StopReason.TOOL_USE, ToolCall.of(longId, "read", json("{}"))),
                    result(longId, false, new TextContent("ok"))));

            String id = body.at("/messages/1/content/0/id").asString();
            assertThat(id).hasSize(64).matches("[a-zA-Z0-9_-]+").startsWith("call_abc_");
            assertThat(body.at("/messages/2/content/0/tool_use_id").asString()).isEqualTo(id);
        }

        @Test
        void unpairedSurrogatesAreRemoved() {
            var body = build(List.of(UserMessage.of("a\uD800b 😀")));

            assertThat(body.at("/messages/0/content/0/text").asString()).isEqualTo("ab 😀");
        }
    }

    @Nested
    class Thinking {

        @Test
        void offSendsNoThinkingAndKeepsTemperature() {
            var body = body(MODEL, new Context(List.of(UserMessage.of("Hi"))),
                    OPTIONS.withTemperature(0.5));

            assertThat(body.has("thinking")).isFalse();
            assertThat(body.path("temperature").asDouble()).isEqualTo(0.5);
            assertThat(body.path("max_tokens").asInt()).isEqualTo(32_000);
            assertThat(betas(OPTIONS, MODEL)).isEmpty();
        }

        @Test
        void budgetThinkingDropsTemperatureAndAddsTheBeta() {
            var body = body(MODEL, new Context(List.of(UserMessage.of("Hi"))),
                    OPTIONS.withThinking(ThinkingLevel.HIGH).withTemperature(0.5));

            assertThat(body.get("thinking")).isEqualTo(Json.MAPPER.readTree("""
                    {"type":"enabled","budget_tokens":16384,"display":"summarized"}"""));
            assertThat(body.has("temperature")).isFalse();
            assertThat(betas(OPTIONS.withThinking(ThinkingLevel.HIGH), MODEL)).containsExactly(AnthropicRequest.INTERLEAVED_THINKING_BETA);
        }

        @Test
        void budgetIsAddedToARequestedLimitWithinTheModelMaximum() {
            var low = AnthropicRequest.thinking(MODEL, OPTIONS.withThinking(ThinkingLevel.LOW).withMaxTokens(4000));
            var high = AnthropicRequest.thinking(MODEL, OPTIONS.withThinking(ThinkingLevel.HIGH).withMaxTokens(30_000));

            assertThat(low).isEqualTo(new AnthropicRequest.Thinking.Budget(6048, 2048));
            assertThat(high).isEqualTo(new AnthropicRequest.Thinking.Budget(32_000, 16384));
        }

        @Test
        void budgetLeavesRoomForTheAnswer() {
            var small = new Model("s", "S", "anthropic", Api.ANTHROPIC_MESSAGES, "x", true, Set.of(InputType.TEXT),
                    100_000, 4096, ModelCost.FREE, Map.of());

            assertThat(AnthropicRequest.thinking(small, OPTIONS.withThinking(ThinkingLevel.MEDIUM)))
                    .isEqualTo(new AnthropicRequest.Thinking.Budget(4096, 3072));
            assertThat(AnthropicRequest.thinking(small,
                            OPTIONS.withThinking(ThinkingLevel.MEDIUM).withMaxTokens(1000)))
                    .isEqualTo(new AnthropicRequest.Thinking.Budget(4096, 3072));
        }

        @Test
        void tooSmallABudgetTurnsThinkingOff() {
            var tiny = new Model("s", "S", "anthropic", Api.ANTHROPIC_MESSAGES, "x", true, Set.of(InputType.TEXT),
                    100_000, 1500, ModelCost.FREE, Map.of());

            assertThat(AnthropicRequest.thinking(tiny, OPTIONS.withThinking(ThinkingLevel.HIGH)))
                    .isEqualTo(new AnthropicRequest.Thinking.Off(1500));
        }

        @Test
        void adaptiveModelsGetAnEffortLevel() {
            var adaptive = MODEL.withCompat(new ModelCompat(true, false, null));

            var body = body(adaptive, new Context(List.of(UserMessage.of("Hi"))),
                    OPTIONS.withThinking(ThinkingLevel.MEDIUM).withMaxTokens(8000));

            assertThat(body.get("thinking")).isEqualTo(Json.MAPPER.readTree("""
                    {"type":"adaptive","display":"summarized"}"""));
            assertThat(body.at("/output_config/effort").asString()).isEqualTo("medium");
            assertThat(body.path("max_tokens").asInt()).isEqualTo(8000);
            assertThat(betas(OPTIONS.withThinking(ThinkingLevel.MEDIUM), adaptive)).isEmpty();
        }

        @Test
        void temperatureIsLeftOutWhenTheModelRejectsIt() {
            var noTemperature = MODEL.withCompat(ModelCompat.DEFAULT.withSupportsTemperature(false));

            var body = body(noTemperature, new Context(List.of(UserMessage.of("Hi"))),
                    OPTIONS.withTemperature(0.2));

            assertThat(body.has("temperature")).isFalse();
        }

        @Test
        void nonReasoningModelsNeverThink() {
            var plain = new Model("p", "P", "anthropic", Api.ANTHROPIC_MESSAGES, "x", false, Set.of(InputType.TEXT),
                    100_000, 4096, ModelCost.FREE, Map.of());

            assertThat(AnthropicRequest.thinking(plain, OPTIONS.withThinking(ThinkingLevel.HIGH)))
                    .isEqualTo(new AnthropicRequest.Thinking.Off(4096));
        }

        @Test
        void effortMapping() {
            assertThat(AnthropicRequest.effort(ThinkingLevel.MINIMAL)).isEqualTo("low");
            assertThat(AnthropicRequest.effort(ThinkingLevel.LOW)).isEqualTo("low");
            assertThat(AnthropicRequest.effort(ThinkingLevel.MEDIUM)).isEqualTo("medium");
            assertThat(AnthropicRequest.effort(ThinkingLevel.MAX)).isEqualTo("high");
        }
    }

    @Test
    void ownBetaHeadersReplaceTheDefaultIgnoringCase() {
        var thinking = OPTIONS.withThinking(ThinkingLevel.HIGH);

        assertThat(betas(thinking.withHeaders(Map.of("Anthropic-Beta", "x")), MODEL)).containsExactly("x");
    }

    @Test
    void toolArgumentsKeepNestedValuesAndNumbers() {
        String arguments = """
                {"n":12345678901234567890,"d":0.1,"list":[1,null,{"a":true}],"o":{}}""";
        var body = build(List.of(UserMessage.of("Hi"),
                assistant(StopReason.TOOL_USE, ToolCall.of("a", "read", json(arguments))),
                result("a", false, new TextContent("ok"))));

        assertThat(body.at("/messages/1/content/0/input")).isEqualTo(json(arguments));
    }
}
