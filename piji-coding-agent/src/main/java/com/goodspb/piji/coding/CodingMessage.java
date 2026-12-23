package com.goodspb.piji.coding;

import com.goodspb.piji.agent.AgentMessage;
import com.goodspb.piji.agent.AppMessage;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserContent;
import com.goodspb.piji.ai.UserMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/**
 * The coding agent's application messages. {@link #convertToLlm(List)} turns each into a user message, as
 * Pi's {@code convertToLlm} does.
 */
public sealed interface CodingMessage extends AppMessage {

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
            Instant timestamp) implements CodingMessage {

        /** Copies the content. */
        public CustomMessage {
            content = List.copyOf(content);
        }

        @Override
        public String kind() {
            return "custom";
        }
    }

    /**
     * A shell command the user ran directly, without the model, as Pi's {@code bashExecution} message. The
     * model sees the command and its output as a user message, unless the message is excluded from context.
     *
     * @param command the command as typed
     * @param output the output, stdout and stderr merged; the tail when truncated
     * @param exitCode the exit code, or {@code null} when the command was cancelled
     * @param cancelled whether the command was cancelled
     * @param truncated whether the output was cut
     * @param fullOutputPath the file holding all output, when truncated and saved
     * @param fullOutputError why the full output could not be saved, when truncated
     * @param excludeFromContext whether the model never sees the message
     * @param timestamp when the command ended
     */
    record BashExecution(
            String command, String output, @Nullable Integer exitCode, boolean cancelled, boolean truncated,
            @Nullable String fullOutputPath, @Nullable String fullOutputError, boolean excludeFromContext,
            Instant timestamp) implements CodingMessage {

        @Override
        public String kind() {
            return "bashExecution";
        }

        /**
         * Returns the text the model sees, as Pi's {@code bashExecutionToText}.
         *
         * @return the command, its output and how it ended
         */
        public String toText() {
            var text = new StringBuilder("Ran `").append(command).append("`\n");
            if (output.isEmpty()) {
                text.append("(no output)");
            } else {
                text.append("```\n").append(output).append("\n```");
            }
            if (cancelled) {
                text.append("\n\n(command cancelled)");
            } else if (exitCode != null && exitCode != 0) {
                text.append("\n\nCommand exited with code ").append(exitCode);
            }
            if (truncated) {
                text.append("\n\n[").append(truncationNote()).append(']');
            }
            return text.toString();
        }

        /**
         * Returns what a truncated execution says about its full output, as Pi's {@code bashTruncationNote}:
         * where it was saved, or why it could not be.
         *
         * @return the note, meaningful when {@link #truncated()} is set
         */
        public String truncationNote() {
            if (fullOutputPath != null) {
                return "Output truncated. Full output: " + fullOutputPath;
            }
            if (fullOutputError != null) {
                return "Output truncated. Could not save the full output: " + fullOutputError;
            }
            return "Output truncated";
        }
    }

    /**
     * The summary of a branch the conversation came back from.
     *
     * @param summary the summary text
     * @param fromId the entry the conversation left, or {@code root}
     * @param timestamp when the summary was created
     */
    record BranchSummary(String summary, String fromId, Instant timestamp) implements CodingMessage {

        @Override
        public String kind() {
            return "branchSummary";
        }
    }

    /**
     * The summary that stands for compacted history.
     *
     * @param summary the summary text
     * @param tokensBefore the context size before compaction
     * @param timestamp when the summary was created
     */
    record CompactionSummary(String summary, long tokensBefore, Instant timestamp) implements CodingMessage {

        @Override
        public String kind() {
            return "compactionSummary";
        }
    }

    /**
     * Turns a transcript into the messages a request sends: model messages stay as they are, coding messages
     * become user messages, except bash executions excluded from context, and other application messages are
     * dropped.
     *
     * @param messages the transcript
     * @return the messages the model sees
     */
    static List<Message> convertToLlm(List<? extends AgentMessage> messages) {
        var result = new ArrayList<Message>(messages.size());
        for (AgentMessage message : messages) {
            switch (message) {
                case LlmMessage(Message llm) -> result.add(llm);
                case CustomMessage custom -> result.add(new UserMessage(custom.content(), custom.timestamp()));
                case BashExecution bash -> {
                    if (!bash.excludeFromContext()) {
                        result.add(userText(bash.toText(), bash.timestamp()));
                    }
                }
                case BranchSummary branch -> result.add(userText(
                        BRANCH_SUMMARY_PREFIX + branch.summary() + BRANCH_SUMMARY_SUFFIX, branch.timestamp()));
                case CompactionSummary compaction -> result.add(userText(
                        COMPACTION_SUMMARY_PREFIX + compaction.summary() + COMPACTION_SUMMARY_SUFFIX,
                        compaction.timestamp()));
                case AppMessage ignored -> { }
            }
        }
        return List.copyOf(result);
    }

    private static UserMessage userText(String text, Instant timestamp) {
        return new UserMessage(List.of(new TextContent(text)), timestamp);
    }
}
