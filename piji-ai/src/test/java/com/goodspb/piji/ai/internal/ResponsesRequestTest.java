package com.goodspb.piji.ai.internal;

import static com.goodspb.piji.ai.internal.AnthropicRequestTest.json;
import static com.goodspb.piji.ai.internal.AnthropicRequestTest.tool;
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
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

class ResponsesRequestTest {

    static Model model(String id, boolean reasoning, InputType... input) {
        return new Model(id, "M", "openai", Api.OPENAI_RESPONSES, "https://api.openai.com/v1", reasoning,
                Set.of(input.length == 0 ? new InputType[] {InputType.TEXT, InputType.IMAGE} : input), 400_000,
                128_000, ModelCost.FREE, Map.of());
    }

    static final Model GPT = model("gpt-test", true);
    static final Model PLAIN = model("gpt-plain", false);

    static AssistantMessage assistant(AssistantContent... content) {
        return from("openai", Api.OPENAI_RESPONSES, GPT.id(), content);
    }

    static AssistantMessage from(String provider, Api api, String model, AssistantContent... content) {
        return new AssistantMessage(List.of(content), api, provider, model, Usage.EMPTY, StopReason.TOOL_USE, null,
                Instant.EPOCH);
    }

    static ToolResultMessage result(String id, UserContent... content) {
        return new ToolResultMessage(id, "read", List.of(content), null, false, Instant.EPOCH);
    }

    /** The JSON the SDK sends for a request; it adds {@code stream} itself. */
    static ObjectNode body(Model model, Context context, StreamOptions options) {
        return json(AnthropicRequestTest.sdkJson(ResponsesRequest.build(model, context, options, null)._body()));
    }

    static ObjectNode build(Model model, List<? extends Message> messages) {
        return build(model, messages, StreamOptions.defaults());
    }

    static ObjectNode build(Model model, List<? extends Message> messages, StreamOptions options) {
        return body(model, new Context(List.copyOf(messages)), options);
    }

    @Nested
    class Params {

        @Test
        void basicRequestIsStreamedAndNotStored() {
            var body = build(PLAIN, List.of(UserMessage.of("Hi")));

            assertThat(body).isEqualTo(json("""
                    {"model":"gpt-plain",
                     "input":[{"type":"message","role":"user","content":[{"type":"input_text","text":"Hi"}]}],
                     "store":false}"""));
        }

        @Test
        void maxTokensAndTemperatureAreSentWhenGiven() {
            var options = StreamOptions.defaults().withMaxTokens(4).withTemperature(0.5);

            var body = build(PLAIN, List.of(UserMessage.of("Hi")), options);

            assertThat(body.get("max_output_tokens").asInt()).isEqualTo(ResponsesRequest.MIN_OUTPUT_TOKENS);
            assertThat(body.get("temperature").asDouble()).isEqualTo(0.5);
        }

        @Test
        void thinkingAsksForASummaryAndEncryptedReasoning() {
            var body = build(GPT, List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(ThinkingLevel.XHIGH));

            assertThat(body.get("reasoning")).isEqualTo(json("{\"effort\":\"high\",\"summary\":\"auto\"}"));
            assertThat(body.get("include")).isEqualTo(Json.MAPPER.readTree("[\"reasoning.encrypted_content\"]"));
        }

        @Test
        void thinkingOffSendsTheModelsOffEffortIfItHasOne() {
            var withOff = GPT.withCompat(ModelCompat.DEFAULT.withReasoningEffortOff("none"));

            assertThat(build(withOff, List.of(UserMessage.of("Hi"))).get("reasoning"))
                    .isEqualTo(json("{\"effort\":\"none\"}"));
            assertThat(build(GPT, List.of(UserMessage.of("Hi"))).has("reasoning")).isFalse();
            assertThat(build(PLAIN, List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(ThinkingLevel.HIGH)).has("reasoning")).isFalse();
        }

        @Test
        void toolsAreFunctionsAtTheTopLevel() {
            var context = Context.of("Be brief.", List.of(tool("read")), List.of(UserMessage.of("Hi")));

            var body = body(PLAIN, context, StreamOptions.defaults());

            assertThat(body.get("tools")).isEqualTo(Json.MAPPER.readTree("""
                    [{"type":"function","name":"read","description":"Does read",
                      "parameters":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}]"""));
        }
    }

    @Nested
    class Input {

        @Test
        void instructionsUseTheDeveloperRoleForReasoningModels() {
            var messages = List.of(SystemMessage.of("Rules."), UserMessage.of("Hi"));

            assertThat(build(GPT, messages).get("input").get(0)).isEqualTo(
                    json("{\"type\":\"message\",\"role\":\"developer\",\"content\":\"Rules.\"}"));
            assertThat(build(PLAIN, messages).get("input").get(0)).isEqualTo(
                    json("{\"type\":\"message\",\"role\":\"system\",\"content\":\"Rules.\"}"));
        }

        @Test
        void userImagesAreDataUrls() {
            var user = new UserMessage(List.of(new TextContent("look"), new ImageContent("image/png", "AAAA")),
                    Instant.EPOCH);

            var input = build(PLAIN, List.of(user)).get("input");

            assertThat(input.get(0).get("content").get(1)).isEqualTo(json("""
                    {"type":"input_image","detail":"auto","image_url":"data:image/png;base64,AAAA"}"""));
        }

        @Test
        void assistantTurnReplaysReasoningMessagesAndCalls() {
            String reasoning = "{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[],\"encrypted_content\":\"enc\"}";
            var turn = assistant(
                    ThinkingContent.of("thought", reasoning),
                    new TextContent("Reading.", new TextSignature("msg_1", TextSignature.COMMENTARY).encode()),
                    new ToolCall("call_1|fc_1", "read", json("{\"path\":\"a\"}"), null));

            var input = build(GPT, List.of(UserMessage.of("Hi"), turn, result("call_1|fc_1",
                    new TextContent("contents")))).get("input");

            assertThat(input).hasSize(5);
            assertThat(input.get(1)).isEqualTo(json(reasoning));
            assertThat(input.get(2)).isEqualTo(json("""
                    {"type":"message","role":"assistant",
                     "content":[{"type":"output_text","text":"Reading.","annotations":[]}],
                     "status":"completed","id":"msg_1","phase":"commentary"}"""));
            assertThat(input.get(3)).isEqualTo(json("""
                    {"type":"function_call","id":"fc_1","call_id":"call_1","name":"read","status":"completed",
                     "arguments":"{\\"path\\":\\"a\\"}"}"""));
            assertThat(input.get(4)).isEqualTo(json("""
                    {"type":"function_call_output","call_id":"call_1","output":"contents"}"""));
        }

        @Test
        void textWithoutSignatureGetsAFallbackIdAndLongIdsAreHashed() {
            String longId = "msg_" + "x".repeat(80);
            var first = assistant(new TextContent("a"), new TextContent("b", longId));
            var second = assistant(new TextContent("c"));

            var input = build(GPT, List.of(SystemMessage.of("S"), UserMessage.of("Hi"), first,
                    UserMessage.of("More"), second)).get("input");

            assertThat(input.get(2).get("id").asString()).isEqualTo("msg_pi_1");
            assertThat(input.get(3).get("id").asString()).isEqualTo("msg_" + Text.shortHash(longId));
            assertThat(input.get(3).has("phase")).isFalse();
            assertThat(input.get(5).get("id").asString()).isEqualTo("msg_pi_3");
        }

        @Test
        void callsFromAnotherModelOfTheProviderLoseTheirItemId() {
            var call = new ToolCall("call_1|fc_1", "read", json("{}"), null);
            var turn = from("openai", Api.OPENAI_RESPONSES, "gpt-other", call);

            var input = build(GPT, List.of(UserMessage.of("Hi"), turn, result("call_1|fc_1"))).get("input");

            assertThat(input.get(1).has("id")).isFalse();
            assertThat(input.get(1).get("call_id").asString()).isEqualTo("call_1");
        }

        @Test
        void foreignCallIdsAreNormalized() {
            var anthropic = from("anthropic", Api.ANTHROPIC_MESSAGES, "claude",
                    new ToolCall("toolu_01.ab", "read", json("{}"), null));
            var completions = from("openai", Api.OPENAI_COMPLETIONS, "gpt-test",
                    new ToolCall("call_2|item 9", "read", json("{}"), null));

            var input = build(GPT, List.of(UserMessage.of("Hi"), anthropic, result("toolu_01.ab"),
                    UserMessage.of("Again"), completions, result("call_2|item 9"))).get("input");

            assertThat(input.get(1).has("id")).isFalse();
            assertThat(input.get(1).get("call_id").asString()).isEqualTo("toolu_01_ab");
            assertThat(input.get(2).get("call_id").asString()).isEqualTo("toolu_01_ab");
            assertThat(input.get(4).get("id").asString()).isEqualTo("fc_" + Text.shortHash("item 9"));
            assertThat(input.get(4).get("call_id").asString()).isEqualTo("call_2");
            assertThat(input.get(5).get("call_id").asString()).isEqualTo("call_2");
        }

        @Test
        void sameModelItemIdsThatAreNotFunctionCallIdsAreDropped() {
            var turn = assistant(new ToolCall("call_1|item_1", "read", json("{}"), null));

            var input = build(GPT, List.of(UserMessage.of("Hi"), turn, result("call_1|item_1"))).get("input");

            assertThat(input.get(1).has("id")).isFalse();
        }

        @Test
        void toolResultImagesFollowTheTextWhenTheModelSeesImages() {
            // For a text-only model, the image was already replaced by a note before conversion.
            var turn = assistant(new ToolCall("c|fc_1", "read", json("{}"), null));
            var image = new ImageContent("image/png", "AAAA");

            var withImages = build(GPT, List.of(UserMessage.of("Hi"), turn,
                    result("c|fc_1", new TextContent("shot"), image))).get("input");
            var textOnly = build(model("gpt-test", true, InputType.TEXT), List.of(UserMessage.of("Hi"), turn,
                    result("c|fc_1", image))).get("input");
            var empty = build(GPT, List.of(UserMessage.of("Hi"), turn, result("c|fc_1"))).get("input");

            assertThat(withImages.get(2).get("output")).isEqualTo(Json.MAPPER.readTree("""
                    [{"type":"input_text","text":"shot"},
                     {"type":"input_image","detail":"auto","image_url":"data:image/png;base64,AAAA"}]"""));
            assertThat(textOnly.get(2).get("output").asString())
                    .isEqualTo(MessageTransform.TOOL_IMAGE_PLACEHOLDER);
            assertThat(empty.get(2).get("output").asString()).isEqualTo(ResponsesRequest.EMPTY_RESULT);
        }

        @Test
        void thinkingWithoutAReasoningItemIsNotReplayed() {
            var turn = assistant(ThinkingContent.of("plain", "not json"), new TextContent("Hi."));

            var input = build(GPT, List.of(UserMessage.of("Hi"), turn)).get("input");

            assertThat(input).hasSize(2);
            assertThat(input.get(1).get("type").asString()).isEqualTo("message");
        }
    }

    @Nested
    class Signatures {

        @Test
        void textSignaturesRoundTripAndBareIdsAreAccepted() {
            var signature = new TextSignature("msg_1", TextSignature.FINAL_ANSWER);

            assertThat(signature.encode()).isEqualTo("{\"v\":1,\"id\":\"msg_1\",\"phase\":\"final_answer\"}");
            assertThat(TextSignature.parse(signature.encode())).isEqualTo(signature);
            assertThat(TextSignature.parse("{\"v\":1,\"id\":\"msg_2\",\"phase\":\"other\"}"))
                    .isEqualTo(new TextSignature("msg_2", null));
            assertThat(TextSignature.parse("msg_3")).isEqualTo(new TextSignature("msg_3", null));
            assertThat(TextSignature.parse("{broken")).isEqualTo(new TextSignature("{broken", null));
            assertThat(TextSignature.parse(null)).isNull();
        }

        @Test
        void shortHashMatchesPi() {
            // Reference values computed with pi's shortHash.
            assertThat(Text.shortHash("")).isEqualTo("k4n83c7h0j2b");
            assertThat(Text.shortHash("abc")).isEqualTo("y0biex7f9bbh");
            assertThat(Text.shortHash("fc_0123456789abcdef")).isEqualTo("1qbwa93h73gwl");
            assertThat(Text.shortHash("toolu_01ABC|item 中文")).isEqualTo("eq8u7x89nikk");
        }
    }
}
