package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Context;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StreamOptions;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.google.genai.types.Blob;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.FunctionResponseBlob;
import com.google.genai.types.FunctionResponsePart;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.Part;
import com.google.genai.types.ThinkingConfig;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the SDK parameters of a Gemini {@code streamGenerateContent} request, following pi's
 * {@code google-generative-ai.ts} and {@code google-shared.ts}.
 *
 * <p>The model id goes in the URL, not the body. The leading system prompt is sent as
 * {@code systemInstruction}; the API has no mid-conversation system messages, so the transcript is collapsed
 * first. Gemini attaches thought signatures to parts of its reply, text and function calls included, and
 * needs each one back on the same part; they are replayed from the signatures of the matching blocks.
 */
public final class GoogleRequest {

    /** Sent as a tool result that has images and no text. */
    static final String IMAGE_ONLY_RESULT = "(see attached image)";

    /** Leads the extra user turn that carries tool result images for models before Gemini 3. */
    static final String TOOL_IMAGES_TEXT = "Tool result image:";

    /** Gemini's limit on the length of a function call id. */
    static final int MAX_ID_LENGTH = 64;

    private static final Pattern GEMINI_VERSION = Pattern.compile("gemini(?:-live)?-(\\d+)");
    private static final Pattern GEMINI_3_PRO_OR_FLASH = Pattern.compile("gemini-3(?:\\.\\d+)?-(?:pro|flash)");
    private static final Pattern GEMMA_4 = Pattern.compile("gemma-?4");
    private static final Pattern BASE64 = Pattern.compile("^[A-Za-z0-9+/_-]+={0,2}$");

    /** Schema keywords whose values map names to subschemas, so their keys are not schema keywords. */
    private static final Set<String> SCHEMA_NAME_MAPS = Set.of(
            "properties", "patternProperties", "$defs", "definitions", "dependentSchemas", "dependencies");

    /** Schema keywords whose values are a subschema or a list of subschemas, not literal data. */
    private static final Set<String> SCHEMA_SUBSCHEMAS = Set.of(
            "additionalProperties", "unevaluatedProperties", "propertyNames", "items", "prefixItems",
            "additionalItems", "unevaluatedItems", "contains", "allOf", "anyOf", "oneOf", "not", "if", "then",
            "else", "contentSchema");

    /** Thinking budgets by level (minimal, low, medium, high) for Gemini 2.5 models. */
    private static final Map<String, int[]> BUDGETS = Map.of(
            "2.5-pro", new int[] {128, 2048, 8192, 32768},
            "2.5-flash-lite", new int[] {512, 2048, 8192, 24576},
            "2.5-flash", new int[] {128, 2048, 8192, 24576});

    private GoogleRequest() {}

    /**
     * What to send, as the SDK takes it.
     *
     * @param contents the conversation
     * @param config the system prompt, the tools and the generation settings
     */
    public record Body(List<Content> contents, GenerateContentConfig config) {}

    /** A turn under construction: later messages can add parts to it. */
    private record Turn(String role, List<Part> parts) {

        Content toContent() {
            return Content.builder().role(role).parts(parts).build();
        }
    }

    /**
     * Builds the request parameters.
     *
     * @param model the target model
     * @param context the transcript
     * @param options the request options
     * @return the SDK parameters
     */
    public static Body build(Model model, Context context, StreamOptions options) {
        List<Message> collapsed = Transcripts.collapse(context).messages();
        List<Message> messages = MessageTransform.apply(
                collapsed, model, (id, source) -> normalizeToolCallId(id, model));

        // Otherwise the SDK sends further requests by itself when the model stops early.
        var config = GenerateContentConfig.builder().automaticContinuation(false);
        if (!messages.isEmpty() && messages.getFirst() instanceof SystemMessage system) {
            String text = Transcripts.systemText(system);
            if (!text.isEmpty()) {
                config.systemInstruction(Content.builder().parts(textPart(text)).build());
            }
        }
        List<Tool> tools = Transcripts.currentTools(collapsed);
        if (!tools.isEmpty()) {
            config.tools(convertTools(tools));
        }
        Double temperature = options.temperature();
        if (temperature != null) {
            config.temperature(temperature.floatValue());
        }
        Integer maxTokens = options.maxTokens();
        if (maxTokens != null) {
            config.maxOutputTokens(maxTokens);
        }
        if (model.reasoning()) {
            config.thinkingConfig(thinkingConfig(model, options.thinking()));
        }
        return new Body(convertMessages(model, messages), config.build());
    }

    // ---- thinking ------------------------------------------------------------------------------------

    /**
     * The requested level is first clamped to the model's levels, so a model that cannot stop thinking gets
     * its lowest level instead of off, as in pi. Newer models take a thinking level, Gemini 2.5 a token
     * budget, and off is a zero budget.
     */
    private static ThinkingConfig thinkingConfig(Model model, ThinkingLevel requested) {
        ThinkingLevel level = model.clampThinking(requested);
        if (level == ThinkingLevel.OFF) {
            return ThinkingConfig.builder().thinkingBudget(0).build();
        }
        var config = ThinkingConfig.builder().includeThoughts(true);
        if (usesThinkingLevel(model.id())) {
            config.thinkingLevel(thinkingLevel(level));
        } else {
            config.thinkingBudget(thinkingBudget(model.id(), level));
        }
        return config.build();
    }

    /** Whether the model takes {@code thinkingLevel} rather than {@code thinkingBudget}. */
    static boolean usesThinkingLevel(String modelId) {
        String id = modelId.toLowerCase();
        Integer major = geminiMajorVersion(id);
        return GEMINI_3_PRO_OR_FLASH.matcher(id).find()
                || (major != null && major >= 4)
                || id.equals("gemini-flash-latest")
                || id.equals("gemini-flash-lite-latest")
                || GEMMA_4.matcher(id).find();
    }

    /** Gemini has no level above {@code XHIGH}, so {@code max} is sent as that. */
    private static String thinkingLevel(ThinkingLevel level) {
        return switch (level) {
            case OFF, MINIMAL -> "MINIMAL";
            case LOW -> "LOW";
            case MEDIUM -> "MEDIUM";
            case HIGH -> "HIGH";
            case XHIGH, MAX -> "XHIGH";
        };
    }

    /** The Gemini 2.5 budget for a level, or -1 (the model decides) for other models; budgets stop at high. */
    private static int thinkingBudget(String modelId, ThinkingLevel level) {
        int index = switch (level) {
            case OFF, MINIMAL -> 0;
            case LOW -> 1;
            case MEDIUM -> 2;
            case HIGH, XHIGH, MAX -> 3;
        };
        for (String family : List.of("2.5-pro", "2.5-flash-lite", "2.5-flash")) {
            if (modelId.contains(family)) {
                return BUDGETS.get(family)[index];
            }
        }
        return -1;
    }

    // ---- ids and model generations -------------------------------------------------------------------

    /** The major version in a Gemini model id, wherever it appears in the id. */
    static @Nullable Integer geminiMajorVersion(String modelId) {
        Matcher matcher = GEMINI_VERSION.matcher(modelId.toLowerCase());
        return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
    }

    /** Whether function calls and responses must carry ids. */
    static boolean requiresToolCallId(String modelId) {
        Integer major = geminiMajorVersion(modelId);
        return modelId.startsWith("claude-") || modelId.startsWith("gpt-oss-") || (major != null && major >= 3);
    }

    /** Gemini 3 and later, and non-Gemini models, take images inside a function response. */
    private static boolean nestsToolImages(String modelId) {
        Integer major = geminiMajorVersion(modelId);
        return major == null || major >= 3;
    }

    private static String normalizeToolCallId(String id, Model model) {
        if (!requiresToolCallId(model.id())) {
            return id;
        }
        String sanitized = id.replaceAll("[^a-zA-Z0-9_-]", "_");
        return sanitized.length() > MAX_ID_LENGTH ? sanitized.substring(0, MAX_ID_LENGTH) : sanitized;
    }

    // ---- messages ------------------------------------------------------------------------------------

    private static List<Content> convertMessages(Model model, List<Message> messages) {
        var turns = new ArrayList<Turn>();
        for (Message message : messages) {
            switch (message) {
                case SystemMessage system -> { }
                case UserMessage user -> convertUser(user, turns);
                case AssistantMessage assistant -> convertAssistant(model, assistant, turns);
                case ToolResultMessage result -> convertToolResult(model, result, turns);
            }
        }
        return turns.stream().map(Turn::toContent).toList();
    }

    private static void convertUser(UserMessage user, List<Turn> turns) {
        if (user.content().isEmpty()) {
            return;
        }
        List<Part> parts = turn(turns, "user");
        for (UserContent block : user.content()) {
            parts.add(switch (block) {
                case TextContent text -> textPart(text.text());
                case ImageContent image -> inlineData(image);
            });
        }
    }

    /**
     * Each block becomes one part, with its signature on that same part. Empty text and thinking are kept
     * only when they carry a signature: Gemini can sign a part with no visible text and needs it back.
     */
    private static void convertAssistant(Model model, AssistantMessage assistant, List<Turn> turns) {
        boolean sameModel = assistant.provider().equals(model.provider()) && assistant.model().equals(model.id());
        var parts = new ArrayList<Part>();
        for (AssistantContent block : assistant.content()) {
            switch (block) {
                case TextContent text -> {
                    String signature = signature(sameModel, text.signature());
                    if (!text.text().isBlank() || signature != null) {
                        parts.add(signed(
                                Part.builder().text(Text.sanitizeSurrogates(text.text())), signature));
                    }
                }
                case ThinkingContent thinking -> {
                    String signature = signature(sameModel, thinking.signature());
                    if (!thinking.redacted() && (!thinking.thinking().isBlank() || signature != null)) {
                        parts.add(signed(
                                Part.builder().thought(true).text(Text.sanitizeSurrogates(thinking.thinking())),
                                signature));
                    }
                }
                case ToolCall call -> {
                    var functionCall = FunctionCall.builder()
                            .name(call.name())
                            .args(SdkJson.toSdkMap(call.arguments()));
                    if (requiresToolCallId(model.id())) {
                        functionCall.id(call.id());
                    }
                    parts.add(signed(
                            Part.builder().functionCall(functionCall.build()),
                            signature(sameModel, call.thoughtSignature())));
                }
            }
        }
        if (!parts.isEmpty()) {
            turn(turns, "model").addAll(parts);
        }
    }

    /** A signature to send back: only to the model that made it, and only if it is base64, as the API needs. */
    private static @Nullable String signature(boolean sameModel, @Nullable String signature) {
        boolean valid = signature != null && signature.length() % 4 == 0 && BASE64.matcher(signature).matches();
        return sameModel && valid ? signature : null;
    }

    private static Part signed(Part.Builder part, @Nullable String signature) {
        if (signature != null) {
            part.thoughtSignature(decode(signature));
        }
        return part.build();
    }

    /** Decodes either base64 alphabet; the SDK encodes the bytes again. */
    private static byte[] decode(String base64) {
        return Base64.getDecoder().decode(base64.replace('-', '+').replace('_', '/'));
    }

    /**
     * A function response goes in a user turn, joining the previous one when that already holds function
     * responses, since every response to one model turn must be in a single user turn.
     */
    private static void convertToolResult(Model model, ToolResultMessage result, List<Turn> turns) {
        var texts = new ArrayList<String>();
        var images = new ArrayList<ImageContent>();
        for (UserContent block : result.content()) {
            switch (block) {
                case TextContent text -> texts.add(text.text());
                case ImageContent image -> {
                    if (model.acceptsImages()) {
                        images.add(image);
                    }
                }
            }
        }
        String text = String.join("\n", texts);
        boolean hasText = !text.isBlank();
        String value = hasText ? Text.sanitizeSurrogates(text) : images.isEmpty() ? "" : IMAGE_ONLY_RESULT;
        boolean nestImages = nestsToolImages(model.id());

        var response = FunctionResponse.builder()
                .name(result.toolName())
                .response(Map.of(result.isError() ? "error" : "output", value));
        if (!images.isEmpty() && nestImages) {
            response.parts(images.stream().map(GoogleRequest::responseImage).toList());
        }
        if (requiresToolCallId(model.id())) {
            response.id(result.toolCallId());
        }
        Part part = Part.builder().functionResponse(response.build()).build();

        Turn last = turns.isEmpty() ? null : turns.getLast();
        boolean joins = last != null && last.role().equals("user")
                && last.parts().stream().anyMatch(other -> other.functionResponse().isPresent());
        (joins ? last.parts() : turn(turns, "user")).add(part);

        if (!images.isEmpty() && !nestImages) {
            List<Part> parts = turn(turns, "user");
            parts.add(textPart(TOOL_IMAGES_TEXT));
            images.forEach(image -> parts.add(inlineData(image)));
        }
    }

    /** Appends a turn with the given role and returns its parts. */
    private static List<Part> turn(List<Turn> turns, String role) {
        var turn = new Turn(role, new ArrayList<>());
        turns.add(turn);
        return turn.parts();
    }

    private static Part textPart(String text) {
        return Part.builder().text(Text.sanitizeSurrogates(text)).build();
    }

    private static Part inlineData(ImageContent image) {
        return Part.builder()
                .inlineData(Blob.builder().mimeType(image.mimeType()).data(decode(image.data())).build())
                .build();
    }

    private static FunctionResponsePart responseImage(ImageContent image) {
        return FunctionResponsePart.builder()
                .inlineData(FunctionResponseBlob.builder()
                        .mimeType(image.mimeType())
                        .data(decode(image.data()))
                        .build())
                .build();
    }

    // ---- tools ---------------------------------------------------------------------------------------

    /** Declares the tools with full JSON Schema in {@code parametersJsonSchema}. */
    private static com.google.genai.types.Tool convertTools(List<Tool> tools) {
        List<FunctionDeclaration> declarations = tools.stream()
                .map(tool -> FunctionDeclaration.builder()
                        .name(tool.name())
                        .description(tool.description())
                        .parametersJsonSchema(SdkJson.toSdk(constAsEnum(tool.parameters(), false)))
                        .build())
                .toList();
        return com.google.genai.types.Tool.builder().functionDeclarations(declarations).build();
    }

    /**
     * Returns a copy of a schema with string and number {@code const} values rewritten as single-value
     * {@code enum}s: Gemini ignores {@code const} in {@code parametersJsonSchema} but honors {@code enum}.
     * Property names and literal data such as defaults and examples are left alone.
     */
    static JsonNode constAsEnum(JsonNode schema, boolean nameMap) {
        if (schema instanceof ArrayNode array) {
            ArrayNode out = Json.MAPPER.createArrayNode();
            array.forEach(item -> out.add(constAsEnum(item, false)));
            return out;
        }
        if (!(schema instanceof ObjectNode object)) {
            return schema;
        }
        ObjectNode out = Json.MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> field : object.properties()) {
            String key = field.getKey();
            JsonNode value = field.getValue();
            if (nameMap || SCHEMA_SUBSCHEMAS.contains(key)) {
                out.set(key, constAsEnum(value, false));
            } else if (SCHEMA_NAME_MAPS.contains(key)) {
                out.set(key, constAsEnum(value, true));
            } else {
                out.set(key, value.deepCopy());
            }
        }
        JsonNode constant = out.get("const");
        if (!nameMap && constant != null && !out.has("enum") && (constant.isString() || constant.isNumber())) {
            out.remove("const");
            out.putArray("enum").add(constant);
        }
        return out;
    }
}
