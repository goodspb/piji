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
import java.util.ArrayList;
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
 * Builds the body of a Gemini {@code streamGenerateContent} request, following pi's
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
     * Builds the request body.
     *
     * @param model the target model
     * @param context the transcript
     * @param options the request options
     * @return the JSON body
     */
    public static ObjectNode build(Model model, Context context, StreamOptions options) {
        List<Message> collapsed = Transcripts.collapse(context).messages();
        List<Message> messages = MessageTransform.apply(
                collapsed, model, (id, source) -> normalizeToolCallId(id, model));

        ObjectNode body = Json.MAPPER.createObjectNode();
        body.set("contents", convertMessages(model, messages));
        if (!messages.isEmpty() && messages.getFirst() instanceof SystemMessage system) {
            String text = Transcripts.systemText(system);
            if (!text.isEmpty()) {
                body.putObject("systemInstruction").putArray("parts").addObject()
                        .put("text", Text.sanitizeSurrogates(text));
            }
        }
        List<Tool> tools = Transcripts.currentTools(collapsed);
        if (!tools.isEmpty()) {
            body.set("tools", convertTools(tools));
        }
        ObjectNode config = generationConfig(model, options);
        if (!config.isEmpty()) {
            body.set("generationConfig", config);
        }
        return body;
    }

    private static ObjectNode generationConfig(Model model, StreamOptions options) {
        ObjectNode config = Json.MAPPER.createObjectNode();
        Double temperature = options.temperature();
        if (temperature != null) {
            config.put("temperature", temperature);
        }
        Integer maxTokens = options.maxTokens();
        if (maxTokens != null) {
            config.put("maxOutputTokens", maxTokens);
        }
        if (model.reasoning()) {
            config.set("thinkingConfig", thinkingConfig(model, options.thinking()));
        }
        return config;
    }

    // ---- thinking ------------------------------------------------------------------------------------

    /**
     * The requested level is first clamped to the model's levels, so a model that cannot stop thinking gets
     * its lowest level instead of off, as in pi. Newer models take a thinking level, Gemini 2.5 a token
     * budget, and off is a zero budget.
     */
    private static ObjectNode thinkingConfig(Model model, ThinkingLevel requested) {
        ThinkingLevel level = model.clampThinking(requested);
        ObjectNode config = Json.MAPPER.createObjectNode();
        if (level == ThinkingLevel.OFF) {
            config.put("thinkingBudget", 0);
            return config;
        }
        config.put("includeThoughts", true);
        if (usesThinkingLevel(model.id())) {
            config.put("thinkingLevel", thinkingLevel(level));
        } else {
            config.put("thinkingBudget", thinkingBudget(model.id(), level));
        }
        return config;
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

    private static ArrayNode convertMessages(Model model, List<Message> messages) {
        ArrayNode contents = Json.MAPPER.createArrayNode();
        for (Message message : messages) {
            switch (message) {
                case SystemMessage system -> { }
                case UserMessage user -> convertUser(user, contents);
                case AssistantMessage assistant -> convertAssistant(model, assistant, contents);
                case ToolResultMessage result -> convertToolResult(model, result, contents);
            }
        }
        return contents;
    }

    private static void convertUser(UserMessage user, ArrayNode contents) {
        if (user.content().isEmpty()) {
            return;
        }
        ArrayNode parts = turn(contents, "user");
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
    private static void convertAssistant(Model model, AssistantMessage assistant, ArrayNode contents) {
        boolean sameModel = assistant.provider().equals(model.provider()) && assistant.model().equals(model.id());
        var parts = new ArrayList<ObjectNode>();
        for (AssistantContent block : assistant.content()) {
            switch (block) {
                case TextContent text -> {
                    String signature = signature(sameModel, text.signature());
                    if (!text.text().isBlank() || signature != null) {
                        parts.add(signed(textPart(text.text()), signature));
                    }
                }
                case ThinkingContent thinking -> {
                    String signature = signature(sameModel, thinking.signature());
                    if (!thinking.redacted() && (!thinking.thinking().isBlank() || signature != null)) {
                        ObjectNode part = Json.MAPPER.createObjectNode().put("thought", true)
                                .put("text", Text.sanitizeSurrogates(thinking.thinking()));
                        parts.add(signed(part, signature));
                    }
                }
                case ToolCall call -> {
                    ObjectNode part = Json.MAPPER.createObjectNode();
                    ObjectNode functionCall = part.putObject("functionCall");
                    functionCall.put("name", call.name());
                    functionCall.set("args", call.arguments());
                    if (requiresToolCallId(model.id())) {
                        functionCall.put("id", call.id());
                    }
                    parts.add(signed(part, signature(sameModel, call.thoughtSignature())));
                }
            }
        }
        if (!parts.isEmpty()) {
            turn(contents, "model").addAll(parts);
        }
    }

    /** A signature to send back: only to the model that made it, and only if it is base64, as the API needs. */
    private static @Nullable String signature(boolean sameModel, @Nullable String signature) {
        boolean valid = signature != null && signature.length() % 4 == 0 && BASE64.matcher(signature).matches();
        return sameModel && valid ? signature : null;
    }

    private static ObjectNode signed(ObjectNode part, @Nullable String signature) {
        if (signature != null) {
            part.put("thoughtSignature", signature);
        }
        return part;
    }

    /**
     * A function response goes in a user turn, joining the previous one when that already holds function
     * responses, since every response to one model turn must be in a single user turn.
     */
    private static void convertToolResult(Model model, ToolResultMessage result, ArrayNode contents) {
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

        ObjectNode part = Json.MAPPER.createObjectNode();
        ObjectNode response = part.putObject("functionResponse");
        response.put("name", result.toolName());
        response.putObject("response").put(result.isError() ? "error" : "output", value);
        if (!images.isEmpty() && nestImages) {
            ArrayNode imageParts = response.putArray("parts");
            images.forEach(image -> imageParts.add(inlineData(image)));
        }
        if (requiresToolCallId(model.id())) {
            response.put("id", result.toolCallId());
        }

        JsonNode last = contents.isEmpty() ? null : contents.get(contents.size() - 1);
        if (last != null && last.path("role").asString("").equals("user") && hasFunctionResponse(last)) {
            ((ArrayNode) last.get("parts")).add(part);
        } else {
            turn(contents, "user").add(part);
        }

        if (!images.isEmpty() && !nestImages) {
            ArrayNode parts = turn(contents, "user");
            parts.add(textPart(TOOL_IMAGES_TEXT));
            images.forEach(image -> parts.add(inlineData(image)));
        }
    }

    private static boolean hasFunctionResponse(JsonNode content) {
        for (JsonNode part : content.path("parts")) {
            if (part.has("functionResponse")) {
                return true;
            }
        }
        return false;
    }

    /** Appends a turn with the given role and returns its parts. */
    private static ArrayNode turn(ArrayNode contents, String role) {
        ObjectNode content = contents.addObject();
        content.put("role", role);
        return content.putArray("parts");
    }

    private static ObjectNode textPart(String text) {
        return Json.MAPPER.createObjectNode().put("text", Text.sanitizeSurrogates(text));
    }

    private static ObjectNode inlineData(ImageContent image) {
        ObjectNode part = Json.MAPPER.createObjectNode();
        part.putObject("inlineData").put("mimeType", image.mimeType()).put("data", image.data());
        return part;
    }

    // ---- tools ---------------------------------------------------------------------------------------

    /** Declares the tools with full JSON Schema in {@code parametersJsonSchema}. */
    private static ArrayNode convertTools(List<Tool> tools) {
        ArrayNode out = Json.MAPPER.createArrayNode();
        ArrayNode declarations = out.addObject().putArray("functionDeclarations");
        for (Tool tool : tools) {
            ObjectNode node = declarations.addObject();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.set("parametersJsonSchema", constAsEnum(tool.parameters(), false));
        }
        return out;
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
