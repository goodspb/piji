package com.goodspb.piji.session;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.compaction.ContextTokens;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * The messages a session adds to a conversation. The model sees each as a user message, as with Pi's
 * {@code convertToLlm}.
 */
public sealed interface SessionMessage extends ContextMessage {

    /** The text before a compaction summary. */
    String COMPACTION_SUMMARY_PREFIX =
            "The conversation history before this point was compacted into the following summary:\n\n<summary>\n";

    /** The text after a compaction summary. */
    String COMPACTION_SUMMARY_SUFFIX = "\n</summary>";

    /** The text before a branch summary. */
    String BRANCH_SUMMARY_PREFIX =
            "The following is a summary of a branch that this conversation came back from:\n\n<summary>\n";

    /** The text after a branch summary. */
    String BRANCH_SUMMARY_SUFFIX = "</summary>";

    /**
     * Returns when the message was created.
     *
     * @return the creation time
     */
    Instant timestamp();

    /**
     * A message an application or extension adds to the conversation. The model sees its content as a user
     * message.
     *
     * @param customType identifies who added the message
     * @param content the text and images the model sees
     * @param display whether a UI shows the message
     * @param details data for the application only, never sent to the model
     * @param timestamp when the message was created
     */
    record CustomMessage(
            String customType, List<UserContent> content, boolean display, @Nullable JsonNode details,
            Instant timestamp) implements SessionMessage {

        /** Copies the content. */
        public CustomMessage {
            content = List.copyOf(content);
        }

        @Override
        public String kind() {
            return "custom";
        }

        @Override
        public List<Message> toLlm() {
            return List.of(new UserMessage(content, timestamp));
        }

        @Override
        public long estimatedTokens() {
            return ContextTokens.estimateContent(content);
        }
    }

    /**
     * The summary of a branch the conversation came back from.
     *
     * @param summary the summary text
     * @param fromId the entry the conversation left, or {@code root}
     * @param timestamp when the summary was created
     */
    record BranchSummary(String summary, String fromId, Instant timestamp) implements SessionMessage {

        @Override
        public String kind() {
            return "branchSummary";
        }

        @Override
        public List<Message> toLlm() {
            return userText(BRANCH_SUMMARY_PREFIX + summary + BRANCH_SUMMARY_SUFFIX, timestamp);
        }

        @Override
        public long estimatedTokens() {
            return ContextTokens.estimateText(summary);
        }
    }

    /**
     * The summary that stands for compacted history.
     *
     * @param summary the summary text
     * @param tokensBefore the context size before compaction
     * @param timestamp when the summary was created
     */
    record CompactionSummary(String summary, long tokensBefore, Instant timestamp) implements SessionMessage {

        @Override
        public String kind() {
            return "compactionSummary";
        }

        @Override
        public List<Message> toLlm() {
            return userText(COMPACTION_SUMMARY_PREFIX + summary + COMPACTION_SUMMARY_SUFFIX, timestamp);
        }

        @Override
        public long estimatedTokens() {
            return ContextTokens.estimateText(summary);
        }
    }

    /**
     * Turns a transcript into the messages a request sends: model messages stay as they are, a
     * {@link ContextMessage} becomes what it says, and other application messages are dropped.
     *
     * @param messages the transcript
     * @return the messages the model sees
     */
    static List<Message> convertToLlm(List<? extends AgentMessage> messages) {
        var result = new ArrayList<Message>(messages.size());
        for (AgentMessage message : messages) {
            switch (message) {
                case LlmMessage(Message llm) -> result.add(llm);
                case ContextMessage context -> result.addAll(context.toLlm());
                case AppMessage ignored -> { }
            }
        }
        return List.copyOf(result);
    }

    private static List<Message> userText(String text, Instant timestamp) {
        return List.of(new UserMessage(List.of(new TextContent(text)), timestamp));
    }
}
