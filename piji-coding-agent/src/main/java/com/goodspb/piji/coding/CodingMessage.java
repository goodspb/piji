package com.goodspb.piji.coding;

import com.goodspb.piji.ai.Message;
import com.goodspb.piji.ai.TextContent;
import com.goodspb.piji.ai.UserMessage;
import com.goodspb.piji.session.ContextMessage;
import com.goodspb.piji.session.compaction.ContextTokens;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The messages the coding agent adds to those every session has
 * ({@link com.goodspb.piji.session.SessionMessage}).
 */
public sealed interface CodingMessage extends ContextMessage {

    /**
     * Returns when the message was created.
     *
     * @return the creation time
     */
    Instant timestamp();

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

        @Override
        public List<Message> toLlm() {
            return excludeFromContext ? List.of()
                    : List.of(new UserMessage(List.of(new TextContent(toText())), timestamp));
        }

        @Override
        public long estimatedTokens() {
            return excludeFromContext ? 0 : ContextTokens.estimateText(command, output);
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
}
