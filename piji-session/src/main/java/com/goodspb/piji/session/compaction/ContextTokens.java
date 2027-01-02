package com.goodspb.piji.session.compaction;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.ImageContent;
import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.SystemMessage;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ThinkingContent;
import com.goodspb.piji.ai.Tool;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.Transcripts;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.ContextMessage;
import com.goodspb.piji.session.SessionMessage.CompactionSummary;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Context size, as Pi measures it: the provider's token count from the newest response that has one, plus a rough
 * estimate for the messages after it: a token per four characters, or per character for Chinese, Japanese and
 * Korean, which tokenizers split much finer than Latin text. Pi counts four characters per token for every script.
 */
public final class ContextTokens {

    private static final int CHARS_PER_TOKEN = 4;
    /** Pi counts an image as this many characters. */
    private static final int IMAGE_CHARS = 4800;

    private ContextTokens() {}

    /**
     * The context size after a model call, from its usage.
     *
     * @param usage the usage of the response
     * @return the provider's total, or the sum of the parts when the provider gave none
     */
    public static long fromUsage(Usage usage) {
        return usage.totalTokens() > 0
                ? usage.totalTokens()
                : usage.input() + usage.output() + usage.cacheRead() + usage.cacheWrite();
    }

    /**
     * The usage of a response that can be trusted to measure the context: not aborted, not failed and not empty.
     *
     * @param message a transcript message
     * @return its usage, if it is such a response
     */
    public static Optional<Usage> usage(AgentMessage message) {
        if (message instanceof LlmMessage(AssistantMessage assistant)
                && assistant.stopReason() != StopReason.ABORTED && assistant.stopReason() != StopReason.ERROR
                && fromUsage(assistant.usage()) > 0) {
            return Optional.of(assistant.usage());
        }
        return Optional.empty();
    }

    /**
     * Estimates a message's size at a token per four characters, rounded up. Images count as 4800 characters;
     * thinking and tool calls count, and so do the sections and added tools of a system message. A
     * {@link ContextMessage} says its size itself.
     *
     * @param message a transcript message
     * @return the estimated tokens, 0 for messages the model does not see
     */
    public static long estimate(AgentMessage message) {
        return switch (message) {
            case LlmMessage(SystemMessage system) -> tokens(systemChars(system));
            case LlmMessage(UserMessage user) -> estimateContent(user.content());
            case LlmMessage(AssistantMessage assistant) -> tokens(assistantChars(assistant.content()));
            case LlmMessage(ToolResultMessage result) -> estimateContent(result.content());
            case ContextMessage context -> context.estimatedTokens();
            default -> 0;
        };
    }

    /**
     * Estimates the size of text and images, as {@link #estimate(AgentMessage)} does for a user message.
     *
     * @param content the content
     * @return the estimated tokens
     */
    public static long estimateContent(List<UserContent> content) {
        return tokens(contentChars(content));
    }

    /**
     * Estimates the size of some text.
     *
     * @param parts the text; parts are measured together, then rounded up once
     * @return the estimated tokens
     */
    public static long estimateText(String... parts) {
        long chars = 0;
        for (String part : parts) {
            chars += textChars(part);
        }
        return tokens(chars);
    }

    /**
     * The size of a context that may have been compacted. The newest usage measures it only if that response came
     * after the {@link CompactionSummary} at its head: kept responses measured the old, larger context. Otherwise
     * every message is estimated, with the current system message.
     *
     * @param messages the context
     * @return the estimated context tokens
     */
    public static long contextSize(List<? extends AgentMessage> messages) {
        int previous = CompactionPlan.previousCompaction(messages);
        if (previous < 0 || !(messages.get(previous) instanceof CompactionSummary summary)) {
            return contextSize(messages, 0);
        }
        int firstNew = previous + 1;
        while (firstNew < messages.size() && !(messages.get(firstNew) instanceof LlmMessage(AssistantMessage reply)
                && reply.timestamp().isAfter(summary.timestamp()))) {
            firstNew++;
        }
        return contextSize(messages, firstNew);
    }

    /**
     * The size of a context, for a caller that knows which messages came after the last compaction.
     *
     * @param messages the context
     * @param firstNew the index of the first message added since the last compaction; usage before it is ignored
     * @return the estimated context tokens
     */
    public static long contextSize(List<? extends AgentMessage> messages, int firstNew) {
        Estimate estimate = estimate(messages);
        Integer measured = estimate.lastUsageIndex();
        if (measured != null && measured >= firstNew) {
            return estimate.tokens();
        }
        long tokens = 0;
        for (AgentMessage message : messages) {
            if (!(message instanceof LlmMessage(SystemMessage system))) {
                tokens += estimate(message);
            }
        }
        return tokens + Transcripts.currentSystemMessage(AgentMessage.llmMessages(messages))
                .map(system -> estimate(AgentMessage.of(system))).orElse(0L);
    }

    /**
     * Estimates the size of a context: the usage of the newest response that has one, plus estimates for the
     * messages after it; without such a response, estimates for every message.
     *
     * @param messages the context
     * @return the estimate and how it was made
     */
    public static Estimate estimate(List<? extends AgentMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Optional<Usage> usage = usage(messages.get(i));
            if (usage.isPresent()) {
                long trailing = sum(messages.subList(i + 1, messages.size()));
                long measured = fromUsage(usage.get());
                return new Estimate(measured + trailing, measured, trailing, i);
            }
        }
        long all = sum(messages);
        return new Estimate(all, 0, all, null);
    }

    /**
     * Estimates the size of a list of messages by adding up {@link #estimate(AgentMessage)}.
     *
     * @param messages the messages
     * @return the estimated tokens
     */
    public static long sum(List<? extends AgentMessage> messages) {
        long total = 0;
        for (AgentMessage message : messages) {
            total += estimate(message);
        }
        return total;
    }

    /**
     * A context size estimate, Pi's {@code ContextUsageEstimate}.
     *
     * @param tokens the estimated context size
     * @param usageTokens the part measured by the provider
     * @param trailingTokens the part estimated from the messages after the measured response
     * @param lastUsageIndex the index of the measured response, or {@code null} when nothing was measured
     */
    public record Estimate(long tokens, long usageTokens, long trailingTokens, @Nullable Integer lastUsageIndex) {}

    private static long tokens(long chars) {
        return (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }

    private static long systemChars(SystemMessage system) {
        long chars = textChars(system.content());
        for (String section : system.sections().values()) {
            if (section != null) {
                chars += textChars(section);
            }
        }
        if (!system.toolsAdded().isEmpty()) {
            ArrayNode tools = JsonNodeFactory.instance.arrayNode();
            for (Tool tool : system.toolsAdded()) {
                tools.addObject().put("name", tool.name()).put("description", tool.description())
                        .set("parameters", tool.parameters());
            }
            chars += textChars(tools.toString());
        }
        return chars;
    }

    private static long contentChars(List<UserContent> content) {
        long chars = 0;
        for (UserContent block : content) {
            chars += switch (block) {
                case TextContent text -> textChars(text.text());
                case ImageContent image -> IMAGE_CHARS;
            };
        }
        return chars;
    }

    private static long assistantChars(List<AssistantContent> content) {
        long chars = 0;
        for (AssistantContent block : content) {
            chars += switch (block) {
                case TextContent text -> textChars(text.text());
                case ThinkingContent thinking -> textChars(thinking.thinking());
                case ToolCall call -> textChars(call.name()) + textChars(call.arguments().toString());
            };
        }
        return chars;
    }

    /** The length of a text, with a Chinese, Japanese or Korean character counted as a whole token. */
    private static long textChars(String text) {
        long chars = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            int units = Character.charCount(codePoint);
            chars += isCjk(codePoint) ? CHARS_PER_TOKEN : units;
            i += units;
        }
        return chars;
    }

    /** Whether a character is Chinese, Japanese or Korean, including their punctuation and full-width forms. */
    private static boolean isCjk(int codePoint) {
        return codePoint >= 0x1100 && (codePoint <= 0x11FF // Hangul Jamo
                || codePoint >= 0x2E80 && codePoint <= 0xA4CF // radicals, punctuation, kana, ideographs
                || codePoint >= 0xAC00 && codePoint <= 0xD7FF // Hangul syllables
                || codePoint >= 0xF900 && codePoint <= 0xFAFF // compatibility ideographs
                || codePoint >= 0xFE30 && codePoint <= 0xFE4F // compatibility forms
                || codePoint >= 0xFF00 && codePoint <= 0xFFEF // half-width and full-width forms
                || codePoint >= 0x20000 && codePoint <= 0x3FFFF); // supplementary ideographs
    }
}
