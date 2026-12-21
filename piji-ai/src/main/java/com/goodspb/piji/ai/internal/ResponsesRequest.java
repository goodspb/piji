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
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the body of an OpenAI Responses API request, following pi's {@code openai-responses.ts} and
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
     * Builds the request body.
     *
     * @param model the target model
     * @param context the transcript
     * @param options the request options
     * @return the JSON body, with {@code stream: true}
     */
    public static ObjectNode build(Model model, Context context, StreamOptions options) {
        List<Message> collapsed = Transcripts.collapse(context).messages();
        List<Message> messages = MessageTransform.apply(
                collapsed, model, (id, source) -> normalizeToolCallId(id, model, source));

        ObjectNode body = Json.MAPPER.createObjectNode();
        body.put("model", model.id());
        body.set("input", convertMessages(model, messages));
        body.put("stream", true);
        body.put("store", false);
        Integer maxTokens = options.maxTokens();
        if (maxTokens != null) {
            body.put("max_output_tokens", Math.max(maxTokens, MIN_OUTPUT_TOKENS));
        }
        Double temperature = options.temperature();
        if (temperature != null) {
            body.put("temperature", temperature);
        }
        List<Tool> tools = Transcripts.currentTools(collapsed);
        if (!tools.isEmpty()) {
            body.set("tools", convertTools(tools));
        }
        if (model.reasoning()) {
            addReasoning(body, options.thinking(), model.compat().reasoningEffortOff());
        }
        return body;
    }

    /**
     * With thinking on, asks for a reasoning summary and for the encrypted reasoning, which is what lets
     * reasoning carry over to the next request without server-side storage. With thinking off, sends the
     * model's "off" effort. Pi sends {@code none} unless a model opts out; piji's models name the effort that
     * turns reasoning off, and models without one get the server's default.
     */
    private static void addReasoning(ObjectNode body, ThinkingLevel level, @Nullable String effortOff) {
        if (level != ThinkingLevel.OFF) {
            ObjectNode reasoning = body.putObject("reasoning");
            reasoning.put("effort", OpenAiRequest.effort(level));
            reasoning.put("summary", "auto");
            body.putArray("include").add("reasoning.encrypted_content");
        } else if (effortOff != null) {
            body.putObject("reasoning").put("effort", effortOff);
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

    private static ArrayNode convertMessages(Model model, List<Message> messages) {
        ArrayNode out = Json.MAPPER.createArrayNode();
        String instructionRole = model.reasoning() ? "developer" : "system";
        int messageIndex = 0;
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            boolean leadingSystem = i == 0 && message instanceof SystemMessage;
            boolean added = switch (message) {
                case SystemMessage system -> convertSystem(system, instructionRole, out);
                case UserMessage user -> convertUser(user, out);
                case AssistantMessage assistant -> convertAssistant(model, assistant, messageIndex, out);
                case ToolResultMessage result -> convertToolResult(model, result, out);
            };
            if (added && !leadingSystem) {
                messageIndex++;
            }
        }
        return out;
    }

    private static boolean convertSystem(SystemMessage system, String role, ArrayNode out) {
        String text = Transcripts.systemText(system);
        if (!text.isEmpty()) {
            out.addObject().put("role", role).put("content", Text.sanitizeSurrogates(text));
        }
        return true;
    }

    private static boolean convertUser(UserMessage user, ArrayNode out) {
        if (user.content().isEmpty()) {
            return false;
        }
        ObjectNode message = out.addObject();
        message.put("role", "user");
        ArrayNode content = message.putArray("content");
        for (UserContent block : user.content()) {
            content.add(switch (block) {
                case TextContent text -> inputText(text.text());
                case ImageContent image -> inputImage(image);
            });
        }
        return true;
    }

    private static boolean convertAssistant(Model model, AssistantMessage assistant, int index, ArrayNode out) {
        boolean sameProviderAndApi = assistant.provider().equals(model.provider()) && assistant.api() == model.api();
        boolean differentModel = sameProviderAndApi && !assistant.model().equals(model.id());
        var items = new ArrayList<ObjectNode>();
        int textIndex = 0;
        for (AssistantContent block : assistant.content()) {
            switch (block) {
                case ThinkingContent thinking -> {
                    ObjectNode item = reasoningItem(thinking);
                    if (item != null) {
                        items.add(item);
                    }
                }
                case TextContent text -> {
                    String fallbackId = textIndex == 0 ? "msg_pi_" + index : "msg_pi_" + index + "_" + textIndex;
                    textIndex++;
                    items.add(outputMessage(text, fallbackId));
                }
                case ToolCall call -> items.add(functionCall(call, differentModel));
            }
        }
        if (items.isEmpty()) {
            return false;
        }
        items.forEach(out::add);
        return true;
    }

    /**
     * The reasoning item kept in the thinking signature. Thinking only reaches here from the same model, and
     * that model's thinking always carries one; a block without a readable item has nothing to replay.
     */
    private static @Nullable ObjectNode reasoningItem(ThinkingContent thinking) {
        String signature = thinking.signature();
        if (signature == null || signature.isEmpty()) {
            return null;
        }
        try {
            return Json.MAPPER.readTree(signature) instanceof ObjectNode item ? item : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    private static ObjectNode outputMessage(TextContent text, String fallbackId) {
        TextSignature signature = TextSignature.parse(text.signature());
        String id = signature == null ? fallbackId : signature.id();
        if (id.length() > MAX_ID_LENGTH) {
            id = "msg_" + Text.shortHash(id);
        }
        ObjectNode item = Json.MAPPER.createObjectNode();
        item.put("type", "message");
        item.put("role", "assistant");
        ObjectNode part = item.putArray("content").addObject();
        part.put("type", "output_text");
        part.put("text", Text.sanitizeSurrogates(text.text()));
        part.putArray("annotations");
        item.put("status", "completed");
        item.put("id", id);
        if (signature != null && signature.phase() != null) {
            item.put("phase", signature.phase());
        }
        return item;
    }

    /**
     * Replays a tool call with status {@code completed}, as OpenAI returned it. The item id is left out when
     * the call came from another model of this provider, so OpenAI does not check it against reasoning items
     * it never saw, and when it is not a function call id.
     */
    private static ObjectNode functionCall(ToolCall call, boolean differentModel) {
        String id = call.id();
        int separator = id.indexOf('|');
        String callId = separator < 0 ? id : id.substring(0, separator);
        @Nullable String itemId = separator < 0 ? null : itemIdPart(id.substring(separator + 1));
        ObjectNode item = Json.MAPPER.createObjectNode();
        item.put("type", "function_call");
        if (itemId != null && !differentModel && itemId.startsWith("fc_")) {
            item.put("id", itemId);
        }
        item.put("call_id", callId);
        item.put("name", call.name());
        item.put("status", "completed");
        item.put("arguments", Json.MAPPER.writeValueAsString(call.arguments()));
        return item;
    }

    private static boolean convertToolResult(Model model, ToolResultMessage result, ArrayNode out) {
        String id = result.toolCallId();
        int separator = id.indexOf('|');
        ObjectNode item = out.addObject();
        item.put("type", "function_call_output");
        item.put("call_id", separator < 0 ? id : id.substring(0, separator));
        item.set("output", toolResultOutput(model, result.content()));
        return true;
    }

    /** Text alone goes as a string; with images the model can see, as a list of input parts. */
    private static JsonNode toolResultOutput(Model model, List<UserContent> content) {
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
            return Json.MAPPER.getNodeFactory().stringNode(Text.sanitizeSurrogates(result));
        }
        ArrayNode parts = Json.MAPPER.createArrayNode();
        if (hasText) {
            parts.add(inputText(text));
        }
        images.forEach(image -> parts.add(inputImage(image)));
        return parts;
    }

    private static ArrayNode convertTools(List<Tool> tools) {
        ArrayNode out = Json.MAPPER.createArrayNode();
        for (Tool tool : tools) {
            ObjectNode node = out.addObject();
            node.put("type", "function");
            node.put("name", tool.name());
            node.put("description", tool.description());
            node.set("parameters", tool.parameters());
        }
        return out;
    }

    private static ObjectNode inputText(String text) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", "input_text");
        node.put("text", Text.sanitizeSurrogates(text));
        return node;
    }

    private static ObjectNode inputImage(ImageContent image) {
        ObjectNode node = Json.MAPPER.createObjectNode();
        node.put("type", "input_image");
        node.put("detail", "auto");
        node.put("image_url", "data:" + image.mimeType() + ";base64," + image.data());
        return node;
    }
}
