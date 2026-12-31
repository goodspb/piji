package com.goodspb.piji.ai.internal;

import com.anthropic.core.JsonValue;
import com.anthropic.core.ObjectMappers;
import com.anthropic.models.messages.Base64ImageSource;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.ThinkingConfigEnabled;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.fasterxml.jackson.core.JsonProcessingException;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * Builds an Anthropic Messages API request with the SDK's types, following pi's {@code anthropic-messages.ts}.
 *
 * <p>The transcript is collapsed first, since the API has no mid-conversation system messages. Prompt
 * caching marks the system prompt, the last tool and the last user message. Thinking uses a token budget,
 * or adaptive thinking with an effort level on models whose {@code compat} requires it. With thinking off
 * nothing is sent, so the model's default applies.
 */
public final class AnthropicRequest {

    /**
     * The API version sent instead of the SDK's default. From 2026-10-21 on, the API rejects
     * {@code temperature}, and compatible endpoints may not know newer versions.
     */
    static final String API_VERSION = "2023-06-01";

    /** The beta that lets budget-based thinking happen between tool calls. */
    public static final String INTERLEAVED_THINKING_BETA = "interleaved-thinking-2025-05-14";

    /** Stands in for the text of a tool result or user message that has only images. */
    static final String IMAGE_ONLY_TEXT = "(see attached image)";

    /** Tokens always left for the answer when a thinking budget shares {@code max_tokens}. */
    static final int MIN_ANSWER_TOKENS = 1024;

    /** The smallest thinking budget the API accepts. */
    static final int MIN_THINKING_BUDGET = 1024;

    private static final CacheControlEphemeral CACHE = CacheControlEphemeral.builder().build();

    private AnthropicRequest() {}

    /**
     * Builds the request, headers included.
     *
     * @param model the target model
     * @param context the transcript
     * @param options the request options
     * @param apiKey the API key
     * @return the request
     */
    public static MessageCreateParams build(Model model, Context context, StreamOptions options, String apiKey) {
        List<Message> collapsed = Transcripts.collapse(context).messages();
        List<Message> messages = MessageTransform.apply(collapsed, model, AnthropicRequest::normalizeToolCallId);
        Thinking thinking = thinking(model, options);

        var params = MessageCreateParams.builder()
                .model(model.id())
                .maxTokens(thinking.maxTokens())
                .messages(convertMessages(messages));
        if (!messages.isEmpty() && messages.getFirst() instanceof SystemMessage system) {
            String text = Transcripts.systemText(system);
            if (!text.isEmpty()) {
                params.systemOfTextBlockParams(List.of(
                        textBlock(text).toBuilder().cacheControl(CACHE).build()));
            }
        }
        List<Tool> tools = Transcripts.currentTools(collapsed);
        if (!tools.isEmpty()) {
            params.tools(convertTools(tools));
        }
        switch (thinking) {
            case Thinking.Off off -> {
                Double temperature = options.temperature();
                if (temperature != null && model.compat().supportsTemperature()) {
                    // Gone from the SDK's types, but still part of the API version sent.
                    params.putAdditionalBodyProperty("temperature", JsonValue.from(temperature));
                }
            }
            case Thinking.Budget budget -> params.thinking(ThinkingConfigEnabled.builder()
                    .budgetTokens(budget.budgetTokens())
                    .display(ThinkingConfigEnabled.Display.SUMMARIZED)
                    .build());
            case Thinking.Adaptive adaptive -> params
                    .thinking(ThinkingConfigAdaptive.builder()
                            .display(ThinkingConfigAdaptive.Display.SUMMARIZED)
                            .build())
                    .outputConfig(OutputConfig.builder()
                            .effort(OutputConfig.Effort.of(adaptive.effort()))
                            .build());
        }

        // Later headers win: the request's over the model's over ours.
        params.putAdditionalHeader("anthropic-version", API_VERSION);
        params.putAdditionalHeader("x-api-key", apiKey);
        if (thinking instanceof Thinking.Budget) {
            params.putAdditionalHeader("anthropic-beta", INTERLEAVED_THINKING_BETA);
        }
        model.headers().forEach(params::replaceAdditionalHeaders);
        options.headers().forEach(params::replaceAdditionalHeaders);
        return params.build();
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

    private static List<MessageParam> convertMessages(List<Message> messages) {
        var out = new ArrayList<MessageParam>();
        for (int i = 0; i < messages.size(); i++) {
            List<ContentBlockParam> blocks = switch (messages.get(i)) {
                // Only the leading system message is left after collapsing; it went into "system".
                case SystemMessage system -> List.of();
                case UserMessage user -> convertUser(user);
                case AssistantMessage assistant -> convertAssistant(assistant);
                case ToolResultMessage result -> {
                    // Consecutive tool results go into one user message.
                    var results = new ArrayList<ToolResultMessage>();
                    results.add(result);
                    while (i + 1 < messages.size() && messages.get(i + 1) instanceof ToolResultMessage next) {
                        results.add(next);
                        i++;
                    }
                    yield convertToolResults(results);
                }
            };
            if (blocks.isEmpty()) {
                continue;
            }
            if (messages.get(i) instanceof AssistantMessage) {
                out.add(MessageParam.ofAssistantOfContentBlockParams(blocks));
            } else {
                // Caches the conversation so far: a trailing user message gets a breakpoint.
                boolean last = messages.subList(i + 1, messages.size()).stream().allMatch(AnthropicRequest::isBlank);
                out.add(MessageParam.ofUserOfContentBlockParams(last ? withBreakpoint(blocks) : blocks));
            }
        }
        return out;
    }

    /** Whether nothing of a message is sent. */
    private static boolean isBlank(Message message) {
        return switch (message) {
            case SystemMessage system -> true;
            case UserMessage user -> convertUser(user).isEmpty();
            case AssistantMessage assistant -> convertAssistant(assistant).isEmpty();
            case ToolResultMessage result -> false;
        };
    }

    private static List<ContentBlockParam> convertUser(UserMessage user) {
        var blocks = new ArrayList<ContentBlockParam>();
        for (UserContent block : user.content()) {
            switch (block) {
                case TextContent text -> {
                    if (!text.text().isBlank()) {
                        blocks.add(ContentBlockParam.ofText(textBlock(text.text())));
                    }
                }
                case ImageContent image -> blocks.add(ContentBlockParam.ofImage(imageBlock(image)));
            }
        }
        return blocks;
    }

    private static List<ContentBlockParam> convertAssistant(AssistantMessage assistant) {
        var blocks = new ArrayList<ContentBlockParam>();
        for (AssistantContent block : assistant.content()) {
            switch (block) {
                case TextContent text -> {
                    if (!text.text().isBlank()) {
                        blocks.add(ContentBlockParam.ofText(textBlock(text.text())));
                    }
                }
                case ThinkingContent thinking -> convertThinking(thinking).ifPresent(blocks::add);
                case ToolCall call -> blocks.add(ContentBlockParam.ofToolUse(ToolUseBlockParam.builder()
                        .id(call.id())
                        .name(call.name())
                        .input(ToolUseBlockParam.Input.builder()
                                .putAllAdditionalProperties(sdkProperties(call.arguments()))
                                .build())
                        .build()));
            }
        }
        return blocks;
    }

    private static Optional<ContentBlockParam> convertThinking(ThinkingContent thinking) {
        String signature = thinking.signature();
        if (thinking.redacted()) {
            return Optional.of(ContentBlockParam.ofRedactedThinking(signature == null ? "" : signature));
        }
        if (signature == null || signature.isBlank()) {
            // Unsigned thinking (from an aborted stream, say) is not accepted back as thinking.
            return thinking.thinking().isBlank()
                    ? Optional.empty()
                    : Optional.of(ContentBlockParam.ofText(textBlock(thinking.thinking())));
        }
        return Optional.of(ContentBlockParam.ofThinking(ThinkingBlockParam.builder()
                .thinking(Text.sanitizeSurrogates(thinking.thinking()))
                .signature(signature)
                .build()));
    }

    /**
     * Anthropic rejects error tool results that contain images, so their images follow all tool results of
     * the turn, which must come first in the user message.
     */
    private static List<ContentBlockParam> convertToolResults(List<ToolResultMessage> results) {
        var blocks = new ArrayList<ContentBlockParam>();
        var errorImages = new ArrayList<ContentBlockParam>();
        for (ToolResultMessage result : results) {
            List<? extends UserContent> content = result.content();
            var split = MessageTransform.splitErrorImages(result);
            if (split.isPresent()) {
                content = split.get().content();
                errorImages.add(ContentBlockParam.ofText(textBlock(split.get().caption())));
                split.get().images().forEach(image -> errorImages.add(ContentBlockParam.ofImage(imageBlock(image))));
            }
            blocks.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                    .toolUseId(result.toolCallId())
                    .content(toolResultContent(content))
                    .isError(result.isError())
                    .build()));
        }
        blocks.addAll(errorImages);
        return blocks;
    }

    /** Text only becomes one string; with images, a block list that always has some text. */
    private static ToolResultBlockParam.Content toolResultContent(List<? extends UserContent> content) {
        var texts = new ArrayList<String>();
        var blocks = new ArrayList<ToolResultBlockParam.Content.Block>();
        for (UserContent block : content) {
            switch (block) {
                case TextContent text -> {
                    texts.add(text.text());
                    blocks.add(ToolResultBlockParam.Content.Block.ofText(textBlock(text.text())));
                }
                case ImageContent image -> blocks.add(ToolResultBlockParam.Content.Block.ofImage(imageBlock(image)));
            }
        }
        if (texts.size() == blocks.size()) {
            return ToolResultBlockParam.Content.ofString(Text.sanitizeSurrogates(String.join("\n", texts)));
        }
        if (texts.isEmpty()) {
            blocks.addFirst(ToolResultBlockParam.Content.Block.ofText(textBlock(IMAGE_ONLY_TEXT)));
        }
        return ToolResultBlockParam.Content.ofBlocks(blocks);
    }

    /** Returns user message blocks with a cache breakpoint on the last one. */
    private static List<ContentBlockParam> withBreakpoint(List<ContentBlockParam> blocks) {
        ContentBlockParam last = blocks.getLast();
        ContentBlockParam marked;
        if (last.isText()) {
            marked = ContentBlockParam.ofText(last.asText().toBuilder().cacheControl(CACHE).build());
        } else if (last.isImage()) {
            marked = ContentBlockParam.ofImage(last.asImage().toBuilder().cacheControl(CACHE).build());
        } else {
            marked = ContentBlockParam.ofToolResult(last.asToolResult().toBuilder().cacheControl(CACHE).build());
        }
        var out = new ArrayList<>(blocks.subList(0, blocks.size() - 1));
        out.add(marked);
        return out;
    }

    // ---- tools ---------------------------------------------------------------------------------------

    /**
     * Sends an object schema with the parameters' properties and required list. Other root keywords stay
     * out: the API rejects a root {@code anyOf}, {@code oneOf} or {@code allOf}.
     */
    private static List<ToolUnion> convertTools(List<Tool> tools) {
        var out = new ArrayList<ToolUnion>();
        for (int i = 0; i < tools.size(); i++) {
            Tool tool = tools.get(i);
            JsonNode parameters = tool.parameters();
            var required = new ArrayList<String>();
            parameters.path("required").forEach(name -> required.add(name.asString()));
            var schema = com.anthropic.models.messages.Tool.InputSchema.builder()
                    .properties(com.anthropic.models.messages.Tool.InputSchema.Properties.builder()
                            .putAllAdditionalProperties(sdkProperties(parameters.path("properties")))
                            .build())
                    .required(required);
            for (String key : List.of("additionalProperties", "$schema", "$defs", "definitions")) {
                if (parameters.has(key)) {
                    schema.putAdditionalProperty(key, sdkValue(parameters.get(key)));
                }
            }
            var converted = com.anthropic.models.messages.Tool.builder()
                    .name(tool.name())
                    .description(tool.description())
                    .inputSchema(schema.build());
            if (i == tools.size() - 1) {
                converted.cacheControl(CACHE);
            }
            out.add(ToolUnion.ofTool(converted.build()));
        }
        return out;
    }

    // ---- blocks --------------------------------------------------------------------------------------

    private static TextBlockParam textBlock(String text) {
        return TextBlockParam.of(Text.sanitizeSurrogates(text));
    }

    private static ImageBlockParam imageBlock(ImageContent image) {
        return ImageBlockParam.of(Base64ImageSource.builder()
                .mediaType(Base64ImageSource.MediaType.of(image.mimeType()))
                .data(image.data())
                .build());
    }

    private static Map<String, JsonValue> sdkProperties(JsonNode object) {
        var out = new LinkedHashMap<String, JsonValue>();
        object.properties().forEach(entry -> out.put(entry.getKey(), sdkValue(entry.getValue())));
        return out;
    }

    /** Converts a value to the SDK's JSON type, which is built on Jackson 2 while piji uses Jackson 3. */
    private static JsonValue sdkValue(JsonNode node) {
        try {
            return JsonValue.fromJsonNode(ObjectMappers.jsonMapper().readTree(node.toString()));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Not valid JSON: " + node, e);
        }
    }
}
