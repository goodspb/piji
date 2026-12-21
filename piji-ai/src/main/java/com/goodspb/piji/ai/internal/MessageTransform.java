package com.goodspb.piji.ai.internal;

import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

/**
 * Prepares a transcript for a provider, following pi's {@code transformMessages}. Every provider runs it
 * before converting messages to its wire format.
 *
 * <ul>
 *   <li>Images become a placeholder note when the model does not accept images.
 *   <li>Thinking from another model is dropped: signatures only work for the model that made them, and
 *       readable thinking sent as text would look like part of the visible reply. Text and tool calls from
 *       another model lose their signatures for the same reason.
 *   <li>Tool call ids from another model are normalized to what the target API accepts, and the matching
 *       tool results follow.
 *   <li>Failed and aborted assistant turns are skipped; the model retries from the last good state.
 *   <li>Tool calls without a result get a synthetic error result, since APIs reject unanswered calls.
 * </ul>
 */
public final class MessageTransform {

    /** Replaces user images for models without image input. */
    static final String USER_IMAGE_PLACEHOLDER = "(image omitted: model does not support images)";

    /** Replaces tool result images for models without image input. */
    static final String TOOL_IMAGE_PLACEHOLDER = "(tool image omitted: model does not support images)";

    /** Replaces images moved out of an error tool result. */
    static final String ERROR_TOOL_IMAGE_PLACEHOLDER = "(image attached after the tool results)";

    /** The text of a synthetic result for a tool call that was never answered. */
    static final String NO_RESULT = "No result provided";

    private MessageTransform() {}

    /**
     * Applies the transformation.
     *
     * @param messages the transcript
     * @param model the model the request goes to
     * @param normalizeToolCallId maps a tool call id from another model to one the target API accepts
     * @return the transformed transcript; the input is not changed
     */
    public static List<Message> apply(
            List<? extends Message> messages, Model model, UnaryOperator<String> normalizeToolCallId) {
        return apply(messages, model, (id, source) -> normalizeToolCallId.apply(id));
    }

    /**
     * Applies the transformation with an id normalizer that also sees the message the tool call comes from.
     *
     * @param messages the transcript
     * @param model the model the request goes to
     * @param normalizeToolCallId maps a tool call id from another model, given the assistant message that made
     *     the call, to one the target API accepts
     * @return the transformed transcript; the input is not changed
     */
    public static List<Message> apply(
            List<? extends Message> messages,
            Model model,
            BiFunction<String, AssistantMessage, String> normalizeToolCallId) {
        var idMap = new HashMap<String, String>();
        var transformed = new ArrayList<Message>(messages.size());
        for (Message message : messages) {
            transformed.add(transform(downgradeImages(message, model), model, normalizeToolCallId, idMap));
        }
        return answerOrphanedToolCalls(transformed);
    }

    /**
     * Splits the images out of an error tool result, for APIs that reject images in error results. Send
     * the returned content as the tool result, then the caption and images after all tool results of the
     * turn, in the same user message.
     *
     * @param result the tool result
     * @return the split result, or empty when the result is no error or has no images
     */
    public static Optional<SplitErrorResult> splitErrorImages(ToolResultMessage result) {
        if (!result.isError()) {
            return Optional.empty();
        }
        var images = new ArrayList<ImageContent>();
        for (UserContent block : result.content()) {
            if (block instanceof ImageContent image) {
                images.add(image);
            }
        }
        if (images.isEmpty()) {
            return Optional.empty();
        }
        String caption = "Images from the error result of tool call " + result.toolCallId() + " ("
                + result.toolName() + "):";
        return Optional.of(new SplitErrorResult(
                replaceImages(result.content(), ERROR_TOOL_IMAGE_PLACEHOLDER), caption, images));
    }

    private static Message downgradeImages(Message message, Model model) {
        if (model.acceptsImages()) {
            return message;
        }
        return switch (message) {
            case UserMessage user -> new UserMessage(
                    List.<UserContent>copyOf(replaceImages(user.content(), USER_IMAGE_PLACEHOLDER)), user.timestamp());
            case ToolResultMessage result -> new ToolResultMessage(
                    result.toolCallId(),
                    result.toolName(),
                    List.<UserContent>copyOf(replaceImages(result.content(), TOOL_IMAGE_PLACEHOLDER)),
                    result.details(),
                    result.isError(),
                    result.timestamp());
            case SystemMessage system -> system;
            case AssistantMessage assistant -> assistant;
        };
    }

    /** Replaces each run of images with one placeholder, never repeating a placeholder already there. */
    private static List<TextContent> replaceImages(List<UserContent> content, String placeholder) {
        var result = new ArrayList<TextContent>();
        boolean previousWasPlaceholder = false;
        for (UserContent block : content) {
            switch (block) {
                case ImageContent image -> {
                    if (!previousWasPlaceholder) {
                        result.add(new TextContent(placeholder));
                    }
                    previousWasPlaceholder = true;
                }
                case TextContent text -> {
                    result.add(text);
                    previousWasPlaceholder = text.text().equals(placeholder);
                }
            }
        }
        return result;
    }

    private static Message transform(
            Message message,
            Model model,
            BiFunction<String, AssistantMessage, String> normalize,
            Map<String, String> idMap) {
        return switch (message) {
            case SystemMessage system -> system;
            case UserMessage user -> user;
            case ToolResultMessage result -> {
                String id = idMap.get(result.toolCallId());
                yield id == null ? result : new ToolResultMessage(
                        id, result.toolName(), result.content(), result.details(), result.isError(),
                        result.timestamp());
            }
            case AssistantMessage assistant -> transformAssistant(assistant, model, normalize, idMap);
        };
    }

    private static AssistantMessage transformAssistant(
            AssistantMessage message,
            Model model,
            BiFunction<String, AssistantMessage, String> normalize,
            Map<String, String> idMap) {
        boolean sameModel = message.provider().equals(model.provider())
                && message.api() == model.api()
                && message.model().equals(model.id());
        var content = new ArrayList<AssistantContent>(message.content().size());
        for (AssistantContent block : message.content()) {
            switch (block) {
                case ThinkingContent thinking -> {
                    if (sameModel && keepThinking(thinking)) {
                        content.add(thinking);
                    }
                }
                case TextContent text -> content.add(
                        sameModel || text.signature() == null ? text : new TextContent(text.text()));
                case ToolCall call -> {
                    String id = sameModel ? call.id() : normalize.apply(call.id(), message);
                    if (!id.equals(call.id())) {
                        idMap.put(call.id(), id);
                    }
                    String signature = sameModel ? call.thoughtSignature() : null;
                    content.add(id.equals(call.id()) && Objects.equals(signature, call.thoughtSignature())
                            ? call
                            : new ToolCall(id, call.name(), call.arguments(), call.argumentsError(), signature));
                }
            }
        }
        return new AssistantMessage(
                content,
                message.api(),
                message.provider(),
                message.model(),
                message.usage(),
                message.stopReason(),
                message.errorMessage(),
                message.timestamp());
    }

    /** Signed and redacted blocks are kept even when empty: the provider needs them back. */
    private static boolean keepThinking(ThinkingContent thinking) {
        if (thinking.redacted()) {
            return true;
        }
        String signature = thinking.signature();
        return (signature != null && !signature.isEmpty()) || !thinking.thinking().isBlank();
    }

    /**
     * Skips failed turns and gives every unanswered tool call a synthetic error result. A system message
     * between a tool call and its results is held back until after the results.
     */
    private static List<Message> answerOrphanedToolCalls(List<Message> messages) {
        var result = new ArrayList<Message>(messages.size());
        var pending = new Pending();
        for (Message message : messages) {
            switch (message) {
                case AssistantMessage assistant -> {
                    pending.close(result);
                    if (assistant.stopReason() == StopReason.ERROR || assistant.stopReason() == StopReason.ABORTED) {
                        continue;
                    }
                    pending.calls.addAll(assistant.toolCalls());
                    result.add(assistant);
                }
                case ToolResultMessage toolResult -> {
                    pending.answered.add(toolResult.toolCallId());
                    result.add(toolResult);
                }
                case SystemMessage system -> {
                    if (pending.calls.isEmpty()) {
                        result.add(system);
                    } else {
                        pending.heldSystem.add(system);
                    }
                }
                case UserMessage user -> {
                    pending.close(result);
                    result.add(user);
                }
            }
        }
        pending.close(result);
        return result;
    }

    /** Tool calls still waiting for results, and what was held back until they get them. */
    private static final class Pending {
        final List<ToolCall> calls = new ArrayList<>();
        final Set<String> answered = new HashSet<>();
        final List<SystemMessage> heldSystem = new ArrayList<>();

        void close(List<Message> out) {
            for (ToolCall call : calls) {
                if (!answered.contains(call.id())) {
                    out.add(new ToolResultMessage(
                            call.id(), call.name(), List.of(new TextContent(NO_RESULT)), null, true,
                            Instant.EPOCH));
                }
            }
            calls.clear();
            answered.clear();
            out.addAll(heldSystem);
            heldSystem.clear();
        }
    }

    /**
     * An error tool result with its images split out.
     *
     * @param content the result content, each run of images replaced by a note
     * @param caption names the tool call; sent before the images
     * @param images the images, to send after all tool results of the turn
     */
    public record SplitErrorResult(List<TextContent> content, String caption, List<ImageContent> images) {

        /**
         * Copies the lists into unmodifiable ones.
         *
         * @param content the text-only content
         * @param caption the caption
         * @param images the images
         */
        public SplitErrorResult {
            content = List.copyOf(content);
            images = List.copyOf(images);
        }
    }
}
