package com.goodspb.piji.ai.internal;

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
import com.openai.core.JsonField;
import com.openai.core.JsonMissing;
import com.openai.core.ObjectMappers;
import com.openai.models.Reasoning;
import com.openai.models.ReasoningEffort;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFunctionCallOutputItem;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseIncludable;
import com.openai.models.responses.ResponseInputContent;
import com.openai.models.responses.ResponseInputImage;
import com.openai.models.responses.ResponseInputImageContent;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseInputText;
import com.openai.models.responses.ResponseInputTextContent;
import com.openai.models.responses.ResponseOutputMessage;
import com.openai.models.responses.ResponseOutputText;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Builds an OpenAI Responses API request with the SDK's types, following pi's {@code openai-responses.ts} and
 * {@code openai-responses-shared.ts}.
 *
 * <p>Requests are sent with {@code store: false}, so the whole transcript goes with every request. Reasoning
 * comes back encrypted and is replayed from the thinking signature, which holds the reasoning item as JSON;
 * the message id and phase of assistant text are replayed from the text signature. Tool call ids have the
 * form {@code call_id|item_id}.
 *
 * <p>The transcript is collapsed first: like pi's default for this API, mid-conversation system messages
 * are folded into the leading prompt and tools are declared at the top level.
 */
public final class ResponsesRequest {

    /** The smallest {@code max_output_tokens} the API accepts. */
    static final int MIN_OUTPUT_TOKENS = 16;

    /** OpenAI's limit on the length of item ids and of each part of a tool call id. */
    static final int MAX_ID_LENGTH = 64;

    /** Sent as a tool result that has only images the model cannot see, or images and no text. */
    static final String IMAGE_ONLY_RESULT = "(see attached image)";

    /** Sent as a tool result with no content at all. */
    static final String EMPTY_RESULT = "(no tool output)";

    /** Providers whose tool call ids are Responses ids, {@code call_id|item_id}. */
    private static final Set<String> TOOL_CALL_PROVIDERS = Set.of("openai");

    private ResponsesRequest() {}

    /**
     * Builds the request, headers included.
     *
     * @param model the target model
     * @param context the transcript
     * @param options the request options
     * @param apiKey the API key, or {@code null} to send none
     * @return the request
     */
    public static ResponseCreateParams build(
            Model model, Context context, StreamOptions options, @Nullable String apiKey) {
        List<Message> collapsed = Transcripts.collapse(context).messages();
        List<Message> messages = MessageTransform.apply(
                collapsed, model, (id, source) -> normalizeToolCallId(id, model, source));

        var params = ResponseCreateParams.builder()
                .model(model.id())
                .inputOfResponse(convertMessages(model, messages))
                .store(false);
        Integer maxTokens = options.maxTokens();
        if (maxTokens != null) {
            params.maxOutputTokens(Math.max(maxTokens, MIN_OUTPUT_TOKENS));
        }
        Double temperature = options.temperature();
        if (temperature != null) {
            params.temperature(temperature);
        }
        List<Tool> tools = Transcripts.currentTools(collapsed);
        if (!tools.isEmpty()) {
            params.tools(convertTools(tools));
        }
        if (model.reasoning()) {
            addReasoning(params, options.thinking(), model.compat().reasoningEffortOff());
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
     * With thinking on, asks for a reasoning summary and for the encrypted reasoning, which is what lets
     * reasoning carry over to the next request without server-side storage. With thinking off, sends the
     * model's "off" effort. Pi sends {@code none} unless a model opts out; piji's models name the effort that
     * turns reasoning off, and models without one get the server's default.
     */
    private static void addReasoning(
            ResponseCreateParams.Builder params, ThinkingLevel level, @Nullable String effortOff) {
        if (level != ThinkingLevel.OFF) {
            params.reasoning(Reasoning.builder()
                    .effort(ReasoningEffort.of(OpenAiRequest.effort(level)))
                    .summary(Reasoning.Summary.AUTO)
                    .build());
            params.addInclude(ResponseIncludable.REASONING_ENCRYPTED_CONTENT);
        } else if (effortOff != null) {
            params.reasoning(Reasoning.builder().effort(ReasoningEffort.of(effortOff)).build());
        }
    }

    // ---- tool call ids -------------------------------------------------------------------------------

    /**
     * Makes a tool call id from another model acceptable to the Responses API. Ids from other providers lose
     * the characters the API rejects. Responses ids keep both parts; the item id must start with
     * {@code fc_}, and one made by another provider or API is replaced by a hash, since OpenAI checks
     * which items it paired with reasoning.
     *
     * @param id the id
     * @param model the target model
     * @param source the message that made the call
     * @return the normalized id
     */
    static String normalizeToolCallId(String id, Model model, AssistantMessage source) {
        int separator = id.indexOf('|');
        if (!TOOL_CALL_PROVIDERS.contains(model.provider()) || separator < 0) {
            return normalizeIdPart(id);
        }
        String callId = normalizeIdPart(id.substring(0, separator));
        String rawItemId = itemIdPart(id.substring(separator + 1));
        boolean foreign = !source.provider().equals(model.provider()) || source.api() != model.api();
        String itemId = foreign ? foreignItemId(rawItemId) : normalizeIdPart(rawItemId);
        if (!itemId.startsWith("fc_")) {
            itemId = normalizeIdPart("fc_" + itemId);
        }
        return callId + "|" + itemId;
    }

    /** The second part of an id; pi splits on every {@code |} and keeps only the first two parts. */
    private static String itemIdPart(String rest) {
        int next = rest.indexOf('|');
        return next < 0 ? rest : rest.substring(0, next);
    }

    private static String normalizeIdPart(String part) {
        String sanitized = part.replaceAll("[^a-zA-Z0-9_-]", "_");
        String cut = sanitized.length() > MAX_ID_LENGTH ? sanitized.substring(0, MAX_ID_LENGTH) : sanitized;
        return cut.replaceAll("_+$", "");
    }

    private static String foreignItemId(String itemId) {
        String id = "fc_" + Text.shortHash(itemId);
        return id.length() > MAX_ID_LENGTH ? id.substring(0, MAX_ID_LENGTH) : id;
    }

    // ---- messages ------------------------------------------------------------------------------------

    private static List<ResponseInputItem> convertMessages(Model model, List<Message> messages) {
        var out = new ArrayList<ResponseInputItem>();
        var instructionRole = model.reasoning() ? EasyInputMessage.Role.DEVELOPER : EasyInputMessage.Role.SYSTEM;
        int messageIndex = 0;
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            List<ResponseInputItem> items = switch (message) {
                case SystemMessage system -> convertSystem(system, instructionRole);
                case UserMessage user -> convertUser(user);
                case AssistantMessage assistant -> convertAssistant(model, assistant, messageIndex);
                case ToolResultMessage result -> List.of(convertToolResult(model, result));
            };
            out.addAll(items);
            // System messages count even when empty, except the leading one.
            if (message instanceof SystemMessage ? i > 0 : !items.isEmpty()) {
                messageIndex++;
            }
        }
        return out;
    }

    private static List<ResponseInputItem> convertSystem(SystemMessage system, EasyInputMessage.Role role) {
        String text = Transcripts.systemText(system);
        return text.isEmpty()
                ? List.of()
                : List.of(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                        .role(role)
                        .content(Text.sanitizeSurrogates(text))
                        .build()));
    }

    private static List<ResponseInputItem> convertUser(UserMessage user) {
        if (user.content().isEmpty()) {
            return List.of();
        }
        var content = new ArrayList<ResponseInputContent>();
        for (UserContent block : user.content()) {
            content.add(switch (block) {
                case TextContent text -> ResponseInputContent.ofInputText(
                        ResponseInputText.builder().text(Text.sanitizeSurrogates(text.text())).build());
                case ImageContent image -> ResponseInputContent.ofInputImage(ResponseInputImage.builder()
                        .detail(ResponseInputImage.Detail.AUTO)
                        .imageUrl(OpenAiRequest.dataUrl(image))
                        .build());
            });
        }
        return List.of(ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder()
                .role(EasyInputMessage.Role.USER)
                .contentOfResponseInputMessageContentList(content)
                .build()));
    }

    private static List<ResponseInputItem> convertAssistant(Model model, AssistantMessage assistant, int index) {
        boolean sameProviderAndApi = assistant.provider().equals(model.provider()) && assistant.api() == model.api();
        boolean differentModel = sameProviderAndApi && !assistant.model().equals(model.id());
        var items = new ArrayList<ResponseInputItem>();
        int textIndex = 0;
        for (AssistantContent block : assistant.content()) {
            switch (block) {
                case ThinkingContent thinking -> reasoningItem(thinking).ifPresent(items::add);
                case TextContent text -> {
                    String fallbackId = textIndex == 0 ? "msg_pi_" + index : "msg_pi_" + index + "_" + textIndex;
                    textIndex++;
                    items.add(outputMessage(text, fallbackId));
                }
                case ToolCall call -> items.add(functionCall(call, differentModel));
            }
        }
        return items;
    }

    /**
     * The reasoning item kept in the thinking signature. Thinking only reaches here from the same model, and
     * that model's thinking always carries one; a block without a readable item has nothing to replay.
     */
    private static Optional<ResponseInputItem> reasoningItem(ThinkingContent thinking) {
        String signature = thinking.signature();
        if (signature == null || signature.isEmpty()) {
            return Optional.empty();
        }
        try {
            var item = ObjectMappers.jsonMapper().readTree(signature);
            return item.isObject()
                    ? Optional.of(ObjectMappers.jsonMapper().treeToValue(item, ResponseInputItem.class))
                    : Optional.empty();
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    private static ResponseInputItem outputMessage(TextContent text, String fallbackId) {
        TextSignature signature = TextSignature.parse(text.signature());
        String id = signature == null ? fallbackId : signature.id();
        if (id.length() > MAX_ID_LENGTH) {
            id = "msg_" + Text.shortHash(id);
        }
        var message = ResponseOutputMessage.builder()
                .id(id)
                .status(ResponseOutputMessage.Status.COMPLETED)
                .addContent(ResponseOutputText.builder()
                        .text(Text.sanitizeSurrogates(text.text()))
                        .annotations(List.of())
                        .build());
        if (signature != null && signature.phase() != null) {
            message.phase(ResponseOutputMessage.Phase.of(signature.phase()));
        }
        return ResponseInputItem.ofResponseOutputMessage(message.build());
    }

    /**
     * Replays a tool call with status {@code completed}, as OpenAI returned it. The item id is left out when
     * the call came from another model of this provider, so OpenAI does not check it against reasoning items
     * it never saw, and when it is not a function call id.
     */
    private static ResponseInputItem functionCall(ToolCall call, boolean differentModel) {
        String id = call.id();
        int separator = id.indexOf('|');
        String callId = separator < 0 ? id : id.substring(0, separator);
        @Nullable String itemId = separator < 0 ? null : itemIdPart(id.substring(separator + 1));
        var item = ResponseFunctionToolCall.builder()
                .callId(callId)
                .name(call.name())
                .status(ResponseFunctionToolCall.Status.COMPLETED)
                .arguments(Json.MAPPER.writeValueAsString(call.arguments()));
        if (itemId != null && !differentModel && itemId.startsWith("fc_")) {
            item.id(itemId);
        }
        return ResponseInputItem.ofFunctionCall(item.build());
    }

    private static ResponseInputItem convertToolResult(Model model, ToolResultMessage result) {
        String id = result.toolCallId();
        int separator = id.indexOf('|');
        return ResponseInputItem.ofFunctionCallOutput(ResponseInputItem.FunctionCallOutput.builder()
                .callId(separator < 0 ? id : id.substring(0, separator))
                .output(toolResultOutput(model, result.content()))
                .build());
    }

    /** Text alone goes as a string; with images the model can see, as a list of input parts. */
    private static ResponseInputItem.FunctionCallOutput.Output toolResultOutput(
            Model model, List<UserContent> content) {
        var texts = new ArrayList<String>();
        var images = new ArrayList<ImageContent>();
        for (UserContent block : content) {
            switch (block) {
                case TextContent text -> texts.add(text.text());
                case ImageContent image -> images.add(image);
            }
        }
        String text = String.join("\n", texts);
        boolean hasText = !text.isBlank();
        if (images.isEmpty() || !model.acceptsImages()) {
            String result = hasText ? text : images.isEmpty() ? EMPTY_RESULT : IMAGE_ONLY_RESULT;
            return ResponseInputItem.FunctionCallOutput.Output.ofString(Text.sanitizeSurrogates(result));
        }
        var parts = new ArrayList<ResponseFunctionCallOutputItem>();
        if (hasText) {
            parts.add(ResponseFunctionCallOutputItem.ofInputText(
                    ResponseInputTextContent.builder().text(Text.sanitizeSurrogates(text)).build()));
        }
        images.forEach(image -> parts.add(ResponseFunctionCallOutputItem.ofInputImage(
                ResponseInputImageContent.builder()
                        .detail(ResponseInputImageContent.Detail.AUTO)
                        .imageUrl(OpenAiRequest.dataUrl(image))
                        .build())));
        return ResponseInputItem.FunctionCallOutput.Output.ofResponseFunctionCallOutputItemList(parts);
    }

    private static List<com.openai.models.responses.Tool> convertTools(List<Tool> tools) {
        return tools.stream()
                .map(tool -> com.openai.models.responses.Tool.ofFunction(FunctionTool.builder()
                        .name(tool.name())
                        .description(tool.description())
                        .parameters(FunctionTool.Parameters.builder()
                                .putAllAdditionalProperties(OpenAiRequest.sdkProperties(tool.parameters()))
                                .build())
                        // The SDK requires a choice; piji leaves it to the server, as its schemas may not fit.
                        .strict(ResponsesRequest.<Boolean>missing())
                        .build()))
                .toList();
    }

    /** A field that is left out of the request. */
    @SuppressWarnings("unchecked")
    private static <T> JsonField<T> missing() {
        return (JsonField<T>) JsonMissing.of();
    }
}
