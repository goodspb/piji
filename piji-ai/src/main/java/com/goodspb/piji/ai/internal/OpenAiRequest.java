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
import com.openai.core.JsonValue;
import com.openai.models.FunctionDefinition;
import com.openai.models.FunctionParameters;
import com.openai.models.ReasoningEffort;
import com.openai.models.chat.completions.ChatCompletionAssistantMessageParam;
import com.openai.models.chat.completions.ChatCompletionContentPart;
import com.openai.models.chat.completions.ChatCompletionContentPartImage;
import com.openai.models.chat.completions.ChatCompletionContentPartText;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionDeveloperMessageParam;
import com.openai.models.chat.completions.ChatCompletionFunctionTool;
import com.openai.models.chat.completions.ChatCompletionMessageFunctionToolCall;
import com.openai.models.chat.completions.ChatCompletionMessageParam;
import com.openai.models.chat.completions.ChatCompletionMessageToolCall;
import com.openai.models.chat.completions.ChatCompletionStreamOptions;
import com.openai.models.chat.completions.ChatCompletionSystemMessageParam;
import com.openai.models.chat.completions.ChatCompletionTool;
import com.openai.models.chat.completions.ChatCompletionToolMessageParam;
import com.openai.models.chat.completions.ChatCompletionUserMessageParam;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * Builds an OpenAI-compatible Chat Completions request with the SDK's types, following pi's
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
     * Builds the request, headers included.
     *
     * @param model the target model
     * @param context the transcript
     * @param options the request options
     * @param apiKey the API key, or {@code null} to send none
     * @return the request
     */
    public static ChatCompletionCreateParams build(
            Model model, Context context, StreamOptions options, @Nullable String apiKey) {
        OpenAiCompat compat = OpenAiCompat.detect(model);
        List<Message> collapsed = Transcripts.collapse(context).messages();
        List<Message> messages = MessageTransform.apply(collapsed, model, OpenAiRequest::normalizeToolCallId);

        var params = ChatCompletionCreateParams.builder()
                .model(model.id())
                .messages(convertMessages(model, compat, messages))
                .streamOptions(ChatCompletionStreamOptions.builder().includeUsage(true).build());
        if (compat.supportsStore()) {
            params.store(false);
        }
        Integer requested = options.maxTokens();
        int maxTokens = requested == null ? model.maxTokens() : requested;
        params.putAdditionalBodyProperty(compat.maxTokensField(), JsonValue.from(maxTokens));
        Double temperature = options.temperature();
        if (temperature != null) {
            params.temperature(temperature);
        }
        List<Tool> tools = Transcripts.currentTools(collapsed);
        if (!tools.isEmpty()) {
            params.tools(convertTools(tools));
        }
        if (model.reasoning()) {
            addThinking(params, compat, options.thinking(), model.compat().reasoningEffortOff());
        }

        // Later headers win: the request's over the model's over ours.
        if (apiKey != null) {
            params.putAdditionalHeader("Authorization", "Bearer " + apiKey);
        }
        model.headers().forEach(params::replaceAdditionalHeaders);
        options.headers().forEach(params::replaceAdditionalHeaders);
        return params.build();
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
            ChatCompletionCreateParams.Builder params,
            OpenAiCompat compat,
            ThinkingLevel level,
            @Nullable String effortOff) {
        boolean on = level != ThinkingLevel.OFF;
        switch (compat.thinkingFormat()) {
            case OPENAI -> {
                // Without an explicit "off" effort the server picks its default, which may be reasoning.
                @Nullable String effort = on ? effort(level) : effortOff;
                if (effort != null && compat.supportsReasoningEffort()) {
                    params.reasoningEffort(ReasoningEffort.of(effort));
                }
            }
            case DEEPSEEK -> {
                params.putAdditionalBodyProperty(
                        "thinking", JsonValue.from(Map.of("type", on ? "enabled" : "disabled")));
                if (on && compat.supportsReasoningEffort()) {
                    params.reasoningEffort(ReasoningEffort.of(effort(level)));
                }
            }
            case QWEN -> params.putAdditionalBodyProperty("enable_thinking", JsonValue.from(on));
            case OPENROUTER -> params.putAdditionalBodyProperty(
                    "reasoning", JsonValue.from(Map.of("effort", on ? effort(level) : "none")));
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

    private static List<ChatCompletionMessageParam> convertMessages(
            Model model, OpenAiCompat compat, List<Message> messages) {
        var out = new ArrayList<ChatCompletionMessageParam>();
        boolean developer = model.reasoning() && compat.supportsDeveloperRole();
        for (int i = 0; i < messages.size(); i++) {
            switch (messages.get(i)) {
                case SystemMessage system -> {
                    String text = Text.sanitizeSurrogates(Transcripts.systemText(system));
                    if (!text.isEmpty()) {
                        out.add(developer
                                ? ChatCompletionMessageParam.ofDeveloper(
                                        ChatCompletionDeveloperMessageParam.builder().content(text).build())
                                : ChatCompletionMessageParam.ofSystem(
                                        ChatCompletionSystemMessageParam.builder().content(text).build()));
                    }
                }
                case UserMessage user -> convertUser(user).ifPresent(out::add);
                case AssistantMessage assistant -> convertAssistant(model, compat, assistant).ifPresent(out::add);
                case ToolResultMessage result -> {
                    var results = new ArrayList<ToolResultMessage>();
                    results.add(result);
                    while (i + 1 < messages.size() && messages.get(i + 1) instanceof ToolResultMessage next) {
                        results.add(next);
                        i++;
                    }
                    out.addAll(convertToolResults(model, results));
                }
            }
        }
        return out;
    }

    /**
     * Text-only content goes as one string, which every compatible server accepts; with images it goes as a
     * list of parts.
     */
    private static Optional<ChatCompletionMessageParam> convertUser(UserMessage user) {
        var texts = new ArrayList<String>();
        var parts = new ArrayList<ChatCompletionContentPart>();
        for (UserContent block : user.content()) {
            switch (block) {
                case TextContent text -> {
                    if (!text.text().isEmpty()) {
                        texts.add(text.text());
                        parts.add(textPart(text.text()));
                    }
                }
                case ImageContent image -> parts.add(imagePart(image));
            }
        }
        if (parts.isEmpty()) {
            return Optional.empty();
        }
        var message = ChatCompletionUserMessageParam.builder();
        if (texts.size() == parts.size()) {
            message.content(Text.sanitizeSurrogates(String.join("\n", texts)));
        } else {
            message.contentOfArrayOfContentParts(parts);
        }
        return Optional.of(ChatCompletionMessageParam.ofUser(message.build()));
    }

    private static Optional<ChatCompletionMessageParam> convertAssistant(
            Model model, OpenAiCompat compat, AssistantMessage assistant) {
        var text = new StringBuilder();
        var thinking = new ArrayList<String>();
        @Nullable String reasoningField = null;
        var toolCalls = new ArrayList<ChatCompletionMessageToolCall>();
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
                case ToolCall call -> toolCalls.add(toolCall(call));
            }
        }
        if (toolCalls.isEmpty() && text.isEmpty()) {
            // Endpoints reject an assistant message with neither content nor tool calls.
            return Optional.empty();
        }
        var message = ChatCompletionAssistantMessageParam.builder();
        if (text.isEmpty()) {
            // An explicit null, which some endpoints require next to tool calls.
            message.content(Optional.empty());
        } else {
            message.content(Text.sanitizeSurrogates(text.toString()));
        }
        // Thinking only reaches here from the same model; it goes back in the field it came in.
        if (reasoningField != null) {
            message.putAdditionalProperty(
                    reasoningField, JsonValue.from(Text.sanitizeSurrogates(String.join("\n", thinking))));
        }
        if (compat.requiresReasoningContent() && model.reasoning() && !"reasoning_content".equals(reasoningField)) {
            message.putAdditionalProperty("reasoning_content", JsonValue.from(""));
        }
        if (!toolCalls.isEmpty()) {
            message.toolCalls(toolCalls);
        }
        return Optional.of(ChatCompletionMessageParam.ofAssistant(message.build()));
    }

    private static ChatCompletionMessageToolCall toolCall(ToolCall call) {
        return ChatCompletionMessageToolCall.ofFunction(ChatCompletionMessageFunctionToolCall.builder()
                .id(call.id())
                .function(ChatCompletionMessageFunctionToolCall.Function.builder()
                        .name(call.name())
                        .arguments(Json.MAPPER.writeValueAsString(call.arguments()))
                        .build())
                .build());
    }

    /** Each result is a {@code tool} message; their images follow in one user message. */
    private static List<ChatCompletionMessageParam> convertToolResults(Model model, List<ToolResultMessage> results) {
        var out = new ArrayList<ChatCompletionMessageParam>();
        var images = new ArrayList<ChatCompletionContentPart>();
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
            out.add(ChatCompletionMessageParam.ofTool(ChatCompletionToolMessageParam.builder()
                    .content(Text.sanitizeSurrogates(text))
                    .toolCallId(result.toolCallId())
                    .build()));
        }
        if (!images.isEmpty()) {
            images.addFirst(textPart(TOOL_IMAGES_TEXT));
            out.add(ChatCompletionMessageParam.ofUser(
                    ChatCompletionUserMessageParam.builder().contentOfArrayOfContentParts(images).build()));
        }
        return out;
    }

    private static List<ChatCompletionTool> convertTools(List<Tool> tools) {
        return tools.stream()
                .map(tool -> ChatCompletionTool.ofFunction(ChatCompletionFunctionTool.builder()
                        .function(FunctionDefinition.builder()
                                .name(tool.name())
                                .description(tool.description())
                                .parameters(FunctionParameters.builder()
                                        .putAllAdditionalProperties(sdkProperties(tool.parameters()))
                                        .build())
                                .build())
                        .build()))
                .toList();
    }

    /** The properties of a JSON object as the OpenAI SDK's values. */
    static Map<String, JsonValue> sdkProperties(JsonNode object) {
        var out = new LinkedHashMap<String, JsonValue>();
        object.properties().forEach(
                entry -> out.put(entry.getKey(), JsonValue.fromJsonNode(SdkJson.toSdk(entry.getValue()))));
        return out;
    }

    private static ChatCompletionContentPart textPart(String text) {
        return ChatCompletionContentPart.ofText(
                ChatCompletionContentPartText.builder().text(Text.sanitizeSurrogates(text)).build());
    }

    private static ChatCompletionContentPart imagePart(ImageContent image) {
        return ChatCompletionContentPart.ofImageUrl(ChatCompletionContentPartImage.builder()
                .imageUrl(ChatCompletionContentPartImage.ImageUrl.builder().url(dataUrl(image)).build())
                .build());
    }

    /** An image as the data URL both OpenAI APIs take. */
    static String dataUrl(ImageContent image) {
        return "data:" + image.mimeType() + ";base64," + image.data();
    }
}
