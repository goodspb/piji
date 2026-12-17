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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the body of an Anthropic Messages API request, following pi's {@code anthropic-messages.ts}.
 *
 * <p>The transcript is collapsed first, since the API has no mid-conversation system messages. Prompt
 * caching marks the system prompt, the last tool and the last user message. Thinking uses a token budget,
 * or adaptive thinking with an effort level on models whose {@code compat} requires it. With thinking off
 * nothing is sent, so the model's default applies.
 */
public final class AnthropicRequest {

    /** The API version header value. */
    public static final String API_VERSION = "2023-06-01";

    /** The beta that lets budget-based thinking happen between tool calls. */
    public static final String INTERLEAVED_THINKING_BETA = "interleaved-thinking-2025-05-14";

    /** Stands in for the text of a tool result or user message that has only images. */
    static final String IMAGE_ONLY_TEXT = "(see attached image)";

    /** Tokens always left for the answer when a thinking budget shares {@code max_tokens}. */
    static final int MIN_ANSWER_TOKENS = 1024;

    /** The smallest thinking budget the API accepts. */
    static final int MIN_THINKING_BUDGET = 1024;

    private AnthropicRequest() {}

    /**
     * Builds the request body.
     *
     * @param model the target model
     * @param context the transcript
     * @param options the request options
     * @return the JSON body, with {@code stream: true}
     */
    public static ObjectNode build(Model model, Context context, StreamOptions options) {
        List<Message> collapsed = Transcripts.collapse(context).messages();
        List<Message> messages = MessageTransform.apply(collapsed, model, AnthropicRequest::normalizeToolCallId);

        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("model", model.id());
        Thinking thinking = thinking(model, options);
        body.put("max_tokens", thinking.maxTokens());
        body.put("stream", true);

        if (!messages.isEmpty() && messages.getFirst() instanceof SystemMessage system) {
            String text = Transcripts.systemText(system);
            if (!text.isEmpty()) {
                ObjectNode block = body.putArray("system").addObject();
                block.put("type", "text");
                block.put("text", Text.sanitizeSurrogates(text));
                block.set("cache_control", cacheControl());
            }
        }
        body.set("messages", convertMessages(messages));

        List<Tool> tools = Transcripts.currentTools(collapsed);
        if (!tools.isEmpty()) {
            body.set("tools", convertTools(tools));
        }

        switch (thinking) {
            case Thinking.Off off -> {
                Double temperature = options.temperature();
                if (temperature != null && model.compat().supportsTemperature()) {
                    body.put("temperature", temperature);
                }
            }
            case Thinking.Budget budget -> {
                ObjectNode node = body.putObject("thinking");
                node.put("type", "enabled");
                node.put("budget_tokens", budget.budgetTokens());
                node.put("display", "summarized");
            }
            case Thinking.Adaptive adaptive -> {
                ObjectNode node = body.putObject("thinking");
                node.put("type", "adaptive");
                node.put("display", "summarized");
                body.putObject("output_config").put("effort", adaptive.effort());
            }
        }
        return body;
    }

    /**
     * Returns the {@code anthropic-beta} features the request needs, unless the model or request headers
     * set that header themselves.
     *
     * @param body the body from {@link #build(Model, Context, StreamOptions)}
     * @return the beta features, possibly empty
     */
    public static List<String> betas(ObjectNode body) {
        return body.path("thinking").path("type").asString("").equals("enabled")
                ? List.of(INTERLEAVED_THINKING_BETA)
                : List.of();
    }

    /**
     * Makes a tool call id acceptable to Anthropic, which requires {@code ^[a-zA-Z0-9_-]+$} and at most 64
     * characters. Ids from OpenAI's Responses API, for example, are far longer and contain {@code |}.
     *
     * @param id the id
     * @return the normalized id
     */
    public static String normalizeToolCallId(String id) {
        String cleaned = id.replaceAll("[^a-zA-Z0-9_-]", "_");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    // ---- thinking ------------------------------------------------------------------------------------

    /** How the request asks for thinking. */
    sealed interface Thinking {
        int maxTokens();

        record Off(int maxTokens) implements Thinking {}

        record Budget(int maxTokens, int budgetTokens) implements Thinking {}

        record Adaptive(int maxTokens, String effort) implements Thinking {}
    }

    static Thinking thinking(Model model, StreamOptions options) {
        Integer requested = options.maxTokens();
        int maxTokens = requested == null ? model.maxTokens() : requested;
        ThinkingLevel level = options.thinking();
        if (!model.reasoning() || level == ThinkingLevel.OFF) {
            return new Thinking.Off(maxTokens);
        }
        if (model.compat().adaptiveThinking()) {
            return new Thinking.Adaptive(maxTokens, effort(level));
        }
        // As in pi: the budget comes on top of a requested limit, within the model's maximum, and always
        // leaves room for the answer.
        int budget = budgetTokens(level);
        if (requested != null) {
            maxTokens = Math.min(requested + budget, model.maxTokens());
        }
        budget = Math.min(budget, Math.max(0, maxTokens - MIN_ANSWER_TOKENS));
        if (budget < MIN_THINKING_BUDGET) {
            return new Thinking.Off(maxTokens);
        }
        return new Thinking.Budget(maxTokens, budget);
    }

    /** Pi's default budgets; levels above high use the high budget. */
    static int budgetTokens(ThinkingLevel level) {
        return switch (level) {
            case OFF -> 0;
            case MINIMAL -> 1024;
            case LOW -> 2048;
            case MEDIUM -> 8192;
            case HIGH, XHIGH, MAX -> 16384;
        };
    }

    /**
     * Pi's default effort mapping. Not every adaptive model accepts {@code xhigh} or {@code max}, so the
     * levels above high map to {@code high} until models carry their own mapping.
     */
    static String effort(ThinkingLevel level) {
        return switch (level) {
            case OFF, MINIMAL, LOW -> "low";
            case MEDIUM -> "medium";
            case HIGH, XHIGH, MAX -> "high";
        };
    }

    // ---- messages ------------------------------------------------------------------------------------

    private static ArrayNode convertMessages(List<Message> messages) {
        ArrayNode out = Json.MAPPER.createArrayNode();
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                // Only the leading system message is left after collapsing; it went into "system".
                case SystemMessage system -> { }
                case UserMessage user -> convertUser(user, out);
                case AssistantMessage assistant -> convertAssistant(assistant, out);
                case ToolResultMessage result -> {
                    // Consecutive tool results go into one user message.
                    var results = new ArrayList<ToolResultMessage>();
                    results.add(result);
                    while (i + 1 < messages.size() && messages.get(i + 1) instanceof ToolResultMessage next) {
                        results.add(next);
                        i++;
                    }
                    convertToolResults(results, out);
                }
            }
        }
        markLastUserMessage(out);
        return out;
    }

    private static void convertUser(UserMessage user, ArrayNode out) {
        ArrayNode blocks = Json.MAPPER.createArrayNode();
        for (UserContent block : user.content()) {
            switch (block) {
                case TextContent text -> {
                    if (!text.text().isBlank()) {
                        blocks.add(textBlock(text.text()));
                    }
                }
                case ImageContent image -> blocks.add(imageBlock(image));
            }
        }
        if (!blocks.isEmpty()) {
            ObjectNode message = out.addObject();
            message.put("role", "user");
            message.set("content", blocks);
        }
    }

    private static void convertAssistant(AssistantMessage assistant, ArrayNode out) {
        ArrayNode blocks = Json.MAPPER.createArrayNode();
        for (AssistantContent block : assistant.content()) {
            switch (block) {
                case TextContent text -> {
                    if (!text.text().isBlank()) {
                        blocks.add(textBlock(text.text()));
                    }
                }
                case ThinkingContent thinking -> addThinking(thinking, blocks);
                case ToolCall call -> {
                    ObjectNode node = blocks.addObject();
                    node.put("type", "tool_use");
                    node.put("id", call.id());
                    node.put("name", call.name());
                    node.set("input", call.arguments());
                }
            }
        }
        if (!blocks.isEmpty()) {
            ObjectNode message = out.addObject();
            message.put("role", "assistant");
            message.set("content", blocks);
        }
    }

    private static void addThinking(ThinkingContent thinking, ArrayNode blocks) {
        String signature = thinking.signature();
        if (thinking.redacted()) {
            ObjectNode node = blocks.addObject();
            node.put("type", "redacted_thinking");
            node.put("data", signature == null ? "" : signature);
            return;
        }
        boolean signed = signature != null && !signature.isBlank();
        if (!signed) {
            // Unsigned thinking (from an aborted stream, say) is not accepted back as thinking.
            if (!thinking.thinking().isBlank()) {
                blocks.add(textBlock(thinking.thinking()));
            }
            return;
        }
        ObjectNode node = blocks.addObject();
        node.put("type", "thinking");
        node.put("thinking", Text.sanitizeSurrogates(thinking.thinking()));
        node.put("signature", signature);
    }

    /**
     * Anthropic rejects error tool results that contain images, so their images follow all tool results of
     * the turn, which must come first in the user message.
     */
    private static void convertToolResults(List<ToolResultMessage> results, ArrayNode out) {
        ArrayNode blocks = Json.MAPPER.createArrayNode();
        ArrayNode errorImages = Json.MAPPER.createArrayNode();
        for (ToolResultMessage result : results) {
            List<? extends UserContent> content = result.content();
            var split = MessageTransform.splitErrorImages(result);
            if (split.isPresent()) {
                content = split.get().content();
                errorImages.add(textBlock(split.get().caption()));
                split.get().images().forEach(image -> errorImages.add(imageBlock(image)));
            }
            ObjectNode node = blocks.addObject();
            node.put("type", "tool_result");
            node.put("tool_use_id", result.toolCallId());
            node.set("content", toolResultContent(content));
            node.put("is_error", result.isError());
        }
        blocks.addAll(errorImages);
        ObjectNode message = out.addObject();
        message.put("role", "user");
        message.set("content", blocks);
    }

    /** Text only becomes one string; with images, a block list that always has some text. */
    private static JsonNode toolResultContent(List<? extends UserContent> content) {
        boolean hasImages = content.stream().anyMatch(ImageContent.class::isInstance);
        if (!hasImages) {
            var texts = new ArrayList<String>();
            for (UserContent block : content) {
                if (block instanceof TextContent text) {
                    texts.add(text.text());
                }
            }
            return Json.MAPPER.getNodeFactory().stringNode(Text.sanitizeSurrogates(String.join("\n", texts)));
        }
        ArrayNode blocks = Json.MAPPER.createArrayNode();
        boolean hasText = false;
        for (UserContent block : content) {
            switch (block) {
                case TextContent text -> {
                    blocks.add(textBlock(text.text()));
                    hasText = true;
                }
                case ImageContent image -> blocks.add(imageBlock(image));
            }
        }
        if (!hasText) {
            blocks.insert(0, textBlock(IMAGE_ONLY_TEXT));
        }
        return blocks;
    }

    /** Caches the conversation so far: the last block of a trailing user message gets a breakpoint. */
    private static void markLastUserMessage(ArrayNode messages) {
        if (messages.isEmpty()) {
            return;
        }
        JsonNode last = messages.get(messages.size() - 1);
        if (!last.path("role").asString("").equals("user")) {
            return;
        }
        JsonNode content = last.path("content");
        if (content instanceof ArrayNode blocks && !blocks.isEmpty() && blocks.get(blocks.size() - 1) instanceof ObjectNode block) {
            block.set("cache_control", cacheControl());
        }
    }

    // ---- tools ---------------------------------------------------------------------------------------

    /**
     * Sends an object schema with the parameters' properties and required list. Other root keywords stay
     * out: the API rejects a root {@code anyOf}, {@code oneOf} or {@code allOf}.
     */
    private static ArrayNode convertTools(List<Tool> tools) {
        ArrayNode out = Json.MAPPER.createArrayNode();
        for (Tool tool : tools) {
            JsonNode parameters = tool.parameters();
            ObjectNode schema = Json.MAPPER.createObjectNode();
            schema.put("type", "object");
            schema.set("properties", parameters.has("properties")
                    ? parameters.get("properties")
                    : Json.MAPPER.createObjectNode());
            schema.set("required", parameters.has("required")
                    ? parameters.get("required")
                    : Json.MAPPER.createArrayNode());
            for (String key : List.of("additionalProperties", "$schema", "$defs", "definitions")) {
                if (parameters.has(key)) {
                    schema.set(key, parameters.get(key));
                }
            }
            ObjectNode node = out.addObject();
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.set("input_schema", schema);
        }
        ((ObjectNode) out.get(out.size() - 1)).set("cache_control", cacheControl());
        return out;
    }

    // ---- blocks --------------------------------------------------------------------------------------

    private static ObjectNode textBlock(String text) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", "text");
        node.put("text", Text.sanitizeSurrogates(text));
        return node;
    }

    private static ObjectNode imageBlock(ImageContent image) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", "image");
        ObjectNode source = node.putObject("source");
        source.put("type", "base64");
        source.put("media_type", image.mimeType());
        source.put("data", image.data());
        return node;
    }

    private static ObjectNode cacheControl() {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", "ephemeral");
        return node;
    }

    /**
     * Returns whether any of the header maps sets the given header, ignoring case.
     *
     * @param name the header name
     * @param headerMaps the header maps to search
     * @return {@code true} if a map has the header
     */
    @SafeVarargs
    public static boolean hasHeader(String name, Map<String, String>... headerMaps) {
        for (Map<String, String> headers : headerMaps) {
            for (String key : headers.keySet()) {
                if (key.equalsIgnoreCase(name)) {
                    return true;
                }
            }
        }
        return false;
    }
}
