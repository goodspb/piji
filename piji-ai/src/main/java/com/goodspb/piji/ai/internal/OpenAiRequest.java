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
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the body of an OpenAI-compatible Chat Completions request, following pi's
 * {@code openai-completions.ts}.
 *
 * <p>The transcript is collapsed first, since these APIs have no mid-conversation system messages.
 * Thinking is replayed only to the model that produced it, in the field it arrived in.
 */
public final class OpenAiRequest {

    /** The fields endpoints stream reasoning in, in the order they are looked for. */
    public static final List<String> REASONING_FIELDS = List.of("reasoning_content", "reasoning", "reasoning_text");

    /** Sent as a tool result that has only images. */
    static final String IMAGE_ONLY_RESULT = "(see attached image)";

    /** Sent as a tool result with no content at all. */
    static final String EMPTY_RESULT = "(no tool output)";

    /** Introduces the images of tool results, which go in a user message after the results. */
    static final String TOOL_IMAGES_TEXT = "Attached image(s) from tool result:";

    /** OpenAI's limit on tool call id length. */
    static final int MAX_TOOL_CALL_ID = 40;

    private static final Set<String> REASONING_FIELD_SET = Set.copyOf(REASONING_FIELDS);

    private OpenAiRequest() {}

    /**
     * Builds the request body.
     *
     * @param model the target model
     * @param context the transcript
     * @param options the request options
     * @return the JSON body, with {@code stream: true}
     */
    public static ObjectNode build(Model model, Context context, StreamOptions options) {
        OpenAiCompat compat = OpenAiCompat.detect(model);
        List<Message> collapsed = Transcripts.collapse(context).messages();
        List<Message> messages = MessageTransform.apply(collapsed, model, OpenAiRequest::normalizeToolCallId);

        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("model", model.id());
        body.set("messages", convertMessages(model, compat, messages));
        body.put("stream", true);
        body.putObject("stream_options").put("include_usage", true);
        if (compat.supportsStore()) {
            body.put("store", false);
        }
        Integer maxTokens = options.maxTokens();
        body.put(compat.maxTokensField(), maxTokens == null ? model.maxTokens() : maxTokens);
        Double temperature = options.temperature();
        if (temperature != null) {
            body.put("temperature", temperature);
        }
        List<Tool> tools = Transcripts.currentTools(collapsed);
        if (!tools.isEmpty()) {
            body.set("tools", convertTools(tools));
        }
        if (model.reasoning()) {
            addThinking(body, compat, options.thinking(), model.compat().reasoningEffortOff());
        }
        return body;
    }

    /**
     * Makes a tool call id acceptable to Chat Completions. Ids from OpenAI's Responses API look like
     * {@code call_id|item_id}, where the item id can be hundreds of characters; they become
     * {@code call_id_item_id}, or a prefix and a hash when that is too long. Other ids are cut to 40 characters.
     *
     * @param id the id
     * @return the normalized id
     */
    public static String normalizeToolCallId(String id) {
        int separator = id.indexOf('|');
        if (separator < 0) {
            return id.length() > MAX_TOOL_CALL_ID ? id.substring(0, MAX_TOOL_CALL_ID) : id;
        }
        String callId = id.substring(0, separator).replaceAll("[^a-zA-Z0-9_-]", "_");
        String itemId = id.substring(separator + 1).replaceAll("[^a-zA-Z0-9_-]", "_");
        String combined = itemId.isEmpty() ? callId : callId + "_" + itemId;
        if (combined.length() <= MAX_TOOL_CALL_ID) {
            return combined;
        }
        String hash = HexFormat.of().toHexDigits(id.hashCode());
        return callId.substring(0, Math.min(callId.length(), Math.max(1, MAX_TOOL_CALL_ID - hash.length() - 1)))
                + "_" + hash;
    }

    // ---- thinking ------------------------------------------------------------------------------------

    private static void addThinking(
            ObjectNode body, OpenAiCompat compat, ThinkingLevel level, @Nullable String effortOff) {
        boolean on = level != ThinkingLevel.OFF;
        switch (compat.thinkingFormat()) {
            case OPENAI -> {
                // Without an explicit "off" effort the server picks its default, which may be reasoning.
                @Nullable String effort = on ? effort(level) : effortOff;
                if (effort != null && compat.supportsReasoningEffort()) {
                    body.put("reasoning_effort", effort);
                }
            }
            case DEEPSEEK -> {
                body.putObject("thinking").put("type", on ? "enabled" : "disabled");
                if (on && compat.supportsReasoningEffort()) {
                    body.put("reasoning_effort", effort(level));
                }
            }
            case QWEN -> body.put("enable_thinking", on);
            case OPENROUTER -> body.putObject("reasoning").put("effort", on ? effort(level) : "none");
        }
    }

    /**
     * Maps a thinking level to an effort value. Not every model accepts the levels above high, so they map to
     * {@code high} until models carry their own mapping.
     */
    static String effort(ThinkingLevel level) {
        return switch (level) {
            case OFF, MINIMAL -> "minimal";
            case LOW -> "low";
            case MEDIUM -> "medium";
            case HIGH, XHIGH, MAX -> "high";
        };
    }

    // ---- messages ------------------------------------------------------------------------------------

    private static ArrayNode convertMessages(Model model, OpenAiCompat compat, List<Message> messages) {
        ArrayNode out = Json.MAPPER.createArrayNode();
        String instructionRole = model.reasoning() && compat.supportsDeveloperRole() ? "developer" : "system";
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                case SystemMessage system -> {
                    String text = Transcripts.systemText(system);
                    if (!text.isEmpty()) {
                        ObjectNode message = out.addObject();
                        message.put("role", instructionRole);
                        message.put("content", Text.sanitizeSurrogates(text));
                    }
                }
                case UserMessage user -> convertUser(user, out);
                case AssistantMessage assistant -> convertAssistant(model, compat, assistant, out);
                case ToolResultMessage result -> {
                    var results = new ArrayList<ToolResultMessage>();
                    results.add(result);
                    while (i + 1 < messages.size() && messages.get(i + 1) instanceof ToolResultMessage next) {
                        results.add(next);
                        i++;
                    }
                    convertToolResults(model, results, out);
                }
            }
        }
        return out;
    }

    /**
     * Text-only content goes as one string, which every compatible server accepts; with images it goes as a
     * list of parts.
     */
    private static void convertUser(UserMessage user, ArrayNode out) {
        var parts = new ArrayList<UserContent>();
        boolean hasImages = false;
        for (UserContent block : user.content()) {
            switch (block) {
                case TextContent text -> {
                    if (!text.text().isEmpty()) {
                        parts.add(text);
                    }
                }
                case ImageContent image -> {
                    parts.add(image);
                    hasImages = true;
                }
            }
        }
        if (parts.isEmpty()) {
            return;
        }
        ObjectNode message = out.addObject();
        message.put("role", "user");
        if (!hasImages) {
            var texts = new ArrayList<String>();
            parts.forEach(part -> texts.add(((TextContent) part).text()));
            message.put("content", Text.sanitizeSurrogates(String.join("\n", texts)));
            return;
        }
        ArrayNode content = message.putArray("content");
        for (UserContent part : parts) {
            switch (part) {
                case TextContent text -> content.add(textPart(text.text()));
                case ImageContent image -> content.add(imagePart(image));
            }
        }
    }

    private static void convertAssistant(Model model, OpenAiCompat compat, AssistantMessage assistant, ArrayNode out) {
        var text = new StringBuilder();
        var thinking = new ArrayList<String>();
        @Nullable String reasoningField = null;
        ArrayNode toolCalls = Json.MAPPER.createArrayNode();
        for (AssistantContent block : assistant.content()) {
            switch (block) {
                case TextContent part -> {
                    if (!part.text().isBlank()) {
                        text.append(part.text());
                    }
                }
                case ThinkingContent part -> {
                    if (!part.thinking().isBlank()) {
                        thinking.add(part.thinking());
                        String signature = part.signature();
                        if (reasoningField == null && signature != null && REASONING_FIELD_SET.contains(signature)) {
                            reasoningField = signature;
                        }
                    }
                }
                case ToolCall call -> {
                    ObjectNode node = toolCalls.addObject();
                    node.put("id", call.id());
                    node.put("type", "function");
                    ObjectNode function = node.putObject("function");
                    function.put("name", call.name());
                    function.put("arguments", Json.MAPPER.writeValueAsString(call.arguments()));
                }
            }
        }
        ObjectNode message = Json.MAPPER.createObjectNode();
        message.put("role", "assistant");
        if (text.isEmpty()) {
            message.putNull("content");
        } else {
            message.put("content", Text.sanitizeSurrogates(text.toString()));
        }
        // Thinking only reaches here from the same model; it goes back in the field it came in.
        if (reasoningField != null) {
            message.put(reasoningField, Text.sanitizeSurrogates(String.join("\n", thinking)));
        }
        if (compat.requiresReasoningContent() && model.reasoning() && !message.has("reasoning_content")) {
            message.put("reasoning_content", "");
        }
        if (!toolCalls.isEmpty()) {
            message.set("tool_calls", toolCalls);
        } else if (text.isEmpty()) {
            // Endpoints reject an assistant message with neither content nor tool calls.
            return;
        }
        out.add(message);
    }

    /** Each result is a {@code tool} message; their images follow in one user message. */
    private static void convertToolResults(Model model, List<ToolResultMessage> results, ArrayNode out) {
        ArrayNode images = Json.MAPPER.createArrayNode();
        for (ToolResultMessage result : results) {
            var texts = new ArrayList<String>();
            boolean hasImages = false;
            for (UserContent block : result.content()) {
                switch (block) {
                    case TextContent text -> texts.add(text.text());
                    case ImageContent image -> {
                        hasImages = true;
                        if (model.acceptsImages()) {
                            images.add(imagePart(image));
                        }
                    }
                }
            }
            String text = String.join("\n", texts);
            if (text.isBlank()) {
                text = hasImages ? IMAGE_ONLY_RESULT : EMPTY_RESULT;
            }
            ObjectNode message = out.addObject();
            message.put("role", "tool");
            message.put("content", Text.sanitizeSurrogates(text));
            message.put("tool_call_id", result.toolCallId());
        }
        if (!images.isEmpty()) {
            ObjectNode message = out.addObject();
            message.put("role", "user");
            ArrayNode content = message.putArray("content");
            content.add(textPart(TOOL_IMAGES_TEXT));
            content.addAll(images);
        }
    }

    private static ArrayNode convertTools(List<Tool> tools) {
        ArrayNode out = Json.MAPPER.createArrayNode();
        for (Tool tool : tools) {
            ObjectNode node = out.addObject();
            node.put("type", "function");
            ObjectNode function = node.putObject("function");
            function.put("name", tool.name());
            function.put("description", tool.description());
            function.set("parameters", tool.parameters());
        }
        return out;
    }

    private static ObjectNode textPart(String text) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", "text");
        node.put("text", Text.sanitizeSurrogates(text));
        return node;
    }

    private static ObjectNode imagePart(ImageContent image) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", "image_url");
        node.putObject("image_url").put("url", "data:" + image.mimeType() + ";base64," + image.data());
        return node;
    }
}
