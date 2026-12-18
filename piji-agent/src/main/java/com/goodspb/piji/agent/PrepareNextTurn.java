package com.goodspb.piji.agent;

import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.ai.ToolResultMessage;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Called between two turns of a run, before the next one starts; it can replace the transcript, which is
 * where context compaction happens, or change the model. Must not throw; a hook that throws ends the run with
 * an error.
 */
@FunctionalInterface
public interface PrepareNextTurn {

    /** Changes nothing. */
    PrepareNextTurn NONE = turn -> null;

    /**
     * Prepares the next turn.
     *
     * @param turn the turn that just ended
     * @return {@code null} to change nothing, or the changes for the next turn
     */
    @Nullable Update prepare(Turn turn);

    /**
     * A finished turn.
     *
     * @param message the assistant message of the turn
     * @param toolResults the results of its tool calls
     * @param context the transcript and tools after the turn
     * @param newMessages the messages the run has added so far
     */
    record Turn(
            AssistantMessage message,
            List<ToolResultMessage> toolResults,
            AgentContext context,
            List<AgentMessage> newMessages) {

        /**
         * Copies the lists into unmodifiable lists.
         *
         * @param message the assistant message
         * @param toolResults the tool results
         * @param context the transcript and tools
         * @param newMessages the added messages
         */
        public Turn {
            toolResults = List.copyOf(toolResults);
            newMessages = List.copyOf(newMessages);
        }
    }

    /**
     * Changes for the next turn; {@code null} fields keep the current value.
     *
     * @param messages a transcript to use instead of the current one, or {@code null}
     * @param append messages to add before the next request, with the usual events, or {@code null}
     * @param model the model for the rest of the run, or {@code null}
     * @param thinking the thinking level for the rest of the run, or {@code null}
     */
    record Update(
            @Nullable List<AgentMessage> messages,
            @Nullable List<AgentMessage> append,
            @Nullable Model model,
            @Nullable ThinkingLevel thinking) {

        /**
         * Copies the lists, if any, into unmodifiable lists.
         *
         * @param messages a replacement transcript, or {@code null}
         * @param append messages to add, or {@code null}
         * @param model a new model, or {@code null}
         * @param thinking a new thinking level, or {@code null}
         */
        public Update {
            messages = messages == null ? null : List.copyOf(messages);
            append = append == null ? null : List.copyOf(append);
        }
    }
}
