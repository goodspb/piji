package com.goodspb.piji.session.compaction;

import com.goodspb.piji.ai.AssistantContent;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.ToolCall;
import com.goodspb.piji.ai.ToolResultMessage;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Turns a conversation into plain text for the summary request, Pi's {@code serializeConversation}. As text, the
 * model reads it as something to summarize rather than a conversation to continue.
 *
 * <p>Thinking is left out: providers return summaries of the real reasoning, and replayed thinking can make the
 * request bigger than the context it summarizes. Tool results are cut to 2000 characters.
 */
public final class ConversationText {

    /** The most characters of a tool result kept in the text. */
    static final int TOOL_RESULT_MAX_CHARS = 2000;

    private ConversationText() {}

    /**
     * Serializes messages as {@code [User]:}, {@code [Assistant]:}, {@code [Assistant tool calls]:} and
     * {@code [Tool result]:} blocks separated by blank lines. System messages are skipped.
     *
     * @param messages the messages, already converted for the model
     * @return the text
     */
    public static String serialize(List<? extends Message> messages) {
        var parts = new ArrayList<String>();
        for (Message message : messages) {
            switch (message) {
                case UserMessage user -> {
                    String text = userText(user.content(), "");
                    if (!text.isEmpty()) {
                        parts.add("[User]: " + text);
                    }
                }
                case AssistantMessage assistant -> assistant(assistant, parts);
                case ToolResultMessage result -> {
                    String text = userText(result.content(), "");
                    if (!text.isEmpty()) {
                        parts.add("[Tool result]: " + truncate(text, TOOL_RESULT_MAX_CHARS));
                    }
                }
                default -> { }
            }
        }
        return String.join("\n\n", parts);
    }

    private static void assistant(AssistantMessage assistant, List<String> parts) {
        var texts = new ArrayList<String>();
        var calls = new ArrayList<String>();
        for (AssistantContent block : assistant.content()) {
            if (block instanceof TextContent text) {
                texts.add(text.text());
            } else if (block instanceof ToolCall call) {
                var arguments = new ArrayList<String>();
                for (Map.Entry<String, ?> field : call.arguments().properties()) {
                    arguments.add(field.getKey() + "=" + field.getValue());
                }
                calls.add(call.name() + "(" + String.join(", ", arguments) + ")");
            }
        }
        if (!texts.isEmpty()) {
            parts.add("[Assistant]: " + String.join("\n", texts));
        }
        if (!calls.isEmpty()) {
            parts.add("[Assistant tool calls]: " + String.join("; ", calls));
        }
    }

    private static String userText(List<UserContent> content, String separator) {
        var texts = new ArrayList<String>();
        for (UserContent block : content) {
            if (block instanceof TextContent text) {
                texts.add(text.text());
            }
        }
        return String.join(separator, texts);
    }

    /** Keeps the start of the text, without splitting a surrogate pair, and says how much was cut. */
    static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end))) {
            end--;
        }
        return text.substring(0, end) + "\n\n[... " + (text.length() - maxChars) + " more characters truncated]";
    }
}
