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
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.google.genai.Client;
import com.google.genai.types.ClientOptions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

class GoogleRequestTest {

    static Model model(String id, boolean reasoning) {
        return new Model(id, "M", "google", Api.GOOGLE_GENERATIVE_AI,
                "https://generativelanguage.googleapis.com/v1beta", reasoning,
                Set.of(InputType.TEXT, InputType.IMAGE), 1_000_000, 65_536, ModelCost.FREE, Map.of());
    }

    static final Model GEMINI_4 = model("gemini-4-argon", true);
    static final Model GEMINI_25 = model("gemini-2.5-flash", true);
    static final Model PLAIN = model("gemma-plain", false);

    /** A valid base64 thought signature. */
    static final String SIG = "c2lnbmF0dXJl";

    static AssistantMessage from(Model model, AssistantContent... content) {
        return new AssistantMessage(List.of(content), model.api(), model.provider(), model.id(), Usage.EMPTY,
                StopReason.TOOL_USE, null, Instant.EPOCH);
    }

    static ToolResultMessage result(String id, boolean isError, UserContent... content) {
        return new ToolResultMessage(id, "read", List.of(content), null, isError, Instant.EPOCH);
    }

    static ObjectNode build(Model model, List<? extends Message> messages) {
        return build(model, messages, StreamOptions.defaults());
    }

    static ObjectNode build(Model model, List<? extends Message> messages, StreamOptions options) {
        return wire(model, new Context(List.copyOf(messages)), options);
    }

    /** The JSON that the SDK sends for a request. */
    static ObjectNode wire(Model model, Context context, StreamOptions options) {
        var body = GoogleRequest.build(model, context, options);
        var sent = new Buffer();
        var http = new OkHttpClient.Builder().addInterceptor(chain -> {
            Objects.requireNonNull(chain.request().body()).writeTo(sent);
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                    .body(ResponseBody.create("", null)).build();
        }).build();
        try (var sdk = Client.builder().apiKey("k").vertexAI(false)
                        .clientOptions(ClientOptions.builder().customHttpClient(http).build()).build()) {
            sdk.models.generateContentStream(model.id(), body.contents(), body.config()).close();
            return (ObjectNode) Json.MAPPER.readTree(sent.readUtf8());
        }
    }

    @Nested
    class Params {

        @Test
        void plainRequestHasOnlyContents() {
            var body = build(PLAIN, List.of(UserMessage.of("Hi")));

            assertThat(body).isEqualTo(json("""
                    {"contents":[{"role":"user","parts":[{"text":"Hi"}]}],"generationConfig":{}}"""));
        }

        @Test
        void systemPromptAndToolsAreTopLevel() {
            var body = wire(PLAIN,
                    Context.of("Be brief.", List.of(tool("read")), List.of(UserMessage.of("Hi"))),
                    StreamOptions.defaults());

            assertThat(body.get("systemInstruction")).isEqualTo(json("""
                    {"parts":[{"text":"Be brief."}]}"""));
            assertThat(body.get("tools")).isEqualTo(json("""
                    {"t":[{"functionDeclarations":[{"name":"read","description":"Does read",
                      "parametersJsonSchema":{"type":"object","properties":{"path":{"type":"string"}},
                                              "required":["path"]}}]}]}""").get("t"));
        }

        @Test
        void temperatureAndMaxTokensGoInGenerationConfig() {
            var body = build(PLAIN, List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withTemperature(0.5).withMaxTokens(100));

            assertThat(body.get("generationConfig")).isEqualTo(json("""
                    {"temperature":0.5,"maxOutputTokens":100}"""));
        }

        @Test
        void newerGeminiModelsGetAThinkingLevel() {
            var medium = build(GEMINI_4, List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(ThinkingLevel.MEDIUM));
            var xhigh = build(model("gemini-3.1-pro-preview", true), List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(ThinkingLevel.XHIGH));

            assertThat(medium.at("/generationConfig/thinkingConfig")).isEqualTo(json("""
                    {"includeThoughts":true,"thinkingLevel":"MEDIUM"}"""));
            assertThat(xhigh.at("/generationConfig/thinkingConfig/thinkingLevel").asString()).isEqualTo("HIGH");
        }

        @Test
        void levelsAreClampedToTheModel() {
            var argon = new Model("gemini-4-argon", "M", "google", Api.GOOGLE_GENERATIVE_AI, "u", true,
                    Set.of(InputType.TEXT), 1000, 100, ModelCost.FREE, Map.of(), ModelCompat.DEFAULT,
                    List.of(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH));

            var off = build(argon, List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(ThinkingLevel.OFF));
            var max = build(argon, List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(ThinkingLevel.MAX));

            assertThat(off.at("/generationConfig/thinkingConfig")).isEqualTo(json("""
                    {"includeThoughts":true,"thinkingLevel":"LOW"}"""));
            assertThat(max.at("/generationConfig/thinkingConfig/thinkingLevel").asString()).isEqualTo("XHIGH");
        }

        @Test
        void olderGeminiModelsGetATokenBudget() {
            assertThat(budget("gemini-2.5-flash", ThinkingLevel.MEDIUM)).isEqualTo(8192);
            assertThat(budget("gemini-2.5-flash", ThinkingLevel.HIGH)).isEqualTo(24576);
            assertThat(budget("gemini-2.5-pro", ThinkingLevel.HIGH)).isEqualTo(32768);
            assertThat(budget("gemini-2.5-flash-lite", ThinkingLevel.MINIMAL)).isEqualTo(512);
            assertThat(budget("gemini-2.0-thinking-exp", ThinkingLevel.LOW)).isEqualTo(-1);
        }

        private int budget(String id, ThinkingLevel level) {
            var body = build(model(id, true), List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(level));
            assertThat(body.at("/generationConfig/thinkingConfig/includeThoughts").asBoolean()).isTrue();
            return body.at("/generationConfig/thinkingConfig/thinkingBudget").asInt();
        }

        @Test
        void thinkingOffSendsAZeroBudgetOnlyToReasoningModels() {
            var off = build(GEMINI_4, List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(ThinkingLevel.OFF));
            var plain = build(PLAIN, List.of(UserMessage.of("Hi")),
                    StreamOptions.defaults().withThinking(ThinkingLevel.HIGH));

            assertThat(off.at("/generationConfig/thinkingConfig")).isEqualTo(json("""
                    {"thinkingBudget":0}"""));
            assertThat(plain.get("generationConfig")).isEmpty();
        }

        @Test
        void constBecomesASingleValueEnum() {
            var schema = json("""
                    {"type":"object","properties":{
                       "mode":{"const":"fast"},
                       "const":{"type":"string"},
                       "list":{"type":"array","items":{"anyOf":[{"const":1},{"const":true}]}}}}""");
            var body = wire(PLAIN,
                    Context.of(null, List.of(new Tool("pick", "Pick", schema)), List.of(UserMessage.of("Hi"))),
                    StreamOptions.defaults());

            assertThat(body.at("/tools/0/functionDeclarations/0/parametersJsonSchema")).isEqualTo(json("""
                    {"type":"object","properties":{
                       "mode":{"enum":["fast"]},
                       "const":{"type":"string"},
                       "list":{"type":"array","items":{"anyOf":[{"enum":[1]},{"const":true}]}}}}"""));
            assertThat(schema.at("/properties/mode/const").asString()).isEqualTo("fast");
        }
    }

    @Nested
    class Input {

        @Test
        void userImagesAreInlineData() {
            var body = build(PLAIN, List.of(new UserMessage(
                    List.of(new TextContent("look"), new ImageContent("image/png", "AAAA")), Instant.EPOCH)));

            assertThat(body.get("contents")).isEqualTo(json("""
                    {"c":[{"role":"user","parts":[{"text":"look"},
                          {"inlineData":{"mimeType":"image/png","data":"AAAA"}}]}]}""").get("c"));
        }

        @Test
        void assistantPartsKeepTheirSignatures() {
            var turn = from(GEMINI_4,
                    new ThinkingContent("hmm", SIG, false),
                    new TextContent("reading", SIG),
                    new ToolCall("call_1", "read", json("{\"path\":\"a\"}"), null, SIG));

            var body = build(GEMINI_4, List.of(UserMessage.of("Hi"), turn,
                    result("call_1", false, new TextContent("alpha"))));

            assertThat(body.get("contents")).isEqualTo(json("""
                    {"c":[{"role":"user","parts":[{"text":"Hi"}]},
                          {"role":"model","parts":[
                            {"thought":true,"text":"hmm","thoughtSignature":"c2lnbmF0dXJl"},
                            {"text":"reading","thoughtSignature":"c2lnbmF0dXJl"},
                            {"functionCall":{"name":"read","args":{"path":"a"},"id":"call_1"},
                             "thoughtSignature":"c2lnbmF0dXJl"}]},
                          {"role":"user","parts":[
                            {"functionResponse":{"name":"read","response":{"output":"alpha"},"id":"call_1"}}]}]}""")
                    .get("c"));
        }

        @Test
        void olderModelsGetNoToolCallIds() {
            var turn = from(GEMINI_25, new ToolCall("read_1", "read", json("{}"), null));

            var body = build(GEMINI_25, List.of(UserMessage.of("Hi"), turn,
                    result("read_1", false, new TextContent("alpha"))));

            assertThat(body.at("/contents/1/parts/0/functionCall").has("id")).isFalse();
            assertThat(body.at("/contents/2/parts/0/functionResponse").has("id")).isFalse();
        }

        @Test
        void invalidSignaturesAreDroppedAndEmptyTextNeedsOne() {
            var turn = from(GEMINI_4,
                    new TextContent("", SIG),
                    new TextContent("  ", null),
                    new TextContent("done", "not base64!"));

            var body = build(GEMINI_4, List.of(UserMessage.of("Hi"), turn));

            assertThat(body.at("/contents/1/parts")).isEqualTo(json("""
                    {"p":[{"text":"","thoughtSignature":"c2lnbmF0dXJl"},{"text":"done"}]}""").get("p"));
        }

        @Test
        void consecutiveToolResultsShareOneUserTurn() {
            var turn = from(GEMINI_4,
                    new ToolCall("c1", "read", json("{}"), null),
                    new ToolCall("c2", "read", json("{}"), null));

            var body = build(GEMINI_4, List.of(UserMessage.of("Hi"), turn,
                    result("c1", false, new TextContent("ok")),
                    result("c2", true, new TextContent("boom"))));

            assertThat(body.get("contents")).hasSize(3);
            assertThat(body.at("/contents/2/parts")).isEqualTo(json("""
                    {"p":[{"functionResponse":{"name":"read","response":{"output":"ok"},"id":"c1"}},
                          {"functionResponse":{"name":"read","response":{"error":"boom"},"id":"c2"}}]}""")
                    .get("p"));
        }

        @Test
        void toolImagesAreNestedForGemini3AndLater() {
            var turn = from(GEMINI_4, new ToolCall("c1", "read", json("{}"), null));

            var body = build(GEMINI_4, List.of(UserMessage.of("Hi"), turn,
                    result("c1", false, new ImageContent("image/png", "AAAA"))));

            assertThat(body.at("/contents/2/parts/0/functionResponse")).isEqualTo(json("""
                    {"name":"read","response":{"output":"(see attached image)"},
                     "parts":[{"inlineData":{"mimeType":"image/png","data":"AAAA"}}],"id":"c1"}"""));
        }

        @Test
        void toolImagesFollowInTheirOwnTurnForOlderModels() {
            var turn = from(GEMINI_25, new ToolCall("c1", "read", json("{}"), null));

            var body = build(GEMINI_25, List.of(UserMessage.of("Hi"), turn,
                    result("c1", false, new TextContent("a chart"), new ImageContent("image/png", "AAAA"))));

            assertThat(body.at("/contents/2/parts/0/functionResponse")).isEqualTo(json("""
                    {"name":"read","response":{"output":"a chart"}}"""));
            assertThat(body.at("/contents/3")).isEqualTo(json("""
                    {"role":"user","parts":[{"text":"Tool result image:"},
                                            {"inlineData":{"mimeType":"image/png","data":"AAAA"}}]}"""));
        }

        @Test
        void foreignToolCallIdsAreSanitized() {
            var openai = new AssistantMessage(List.of(new ToolCall("call_1|fc.1", "read", json("{}"), null, "x")),
                    Api.OPENAI_RESPONSES, "openai", "gpt", Usage.EMPTY, StopReason.TOOL_USE, null, Instant.EPOCH);

            var body = build(GEMINI_4, List.of(UserMessage.of("Hi"), openai,
                    result("call_1|fc.1", false, new TextContent("ok"))));

            assertThat(body.at("/contents/1/parts/0")).isEqualTo(json("""
                    {"functionCall":{"name":"read","args":{},"id":"call_1_fc_1"}}"""));
            assertThat(body.at("/contents/2/parts/0/functionResponse/id").asString()).isEqualTo("call_1_fc_1");
        }
    }

    @Test
    void toolArgumentsAreReplayedUnchanged() {
        var arguments = json("""
                {"big":12345678901234567890,"fraction":0.1,"nothing":null,"nested":{"list":[1,null,{}]}}""");
        var turn = from(GEMINI_4, new ToolCall("c1", "read", arguments, null));

        var body = build(GEMINI_4, List.of(UserMessage.of("Go"), turn, result("c1", false, new TextContent("x"))));

        assertThat(body.at("/contents/1/parts/0/functionCall/args")).isEqualTo(arguments);
    }
}
