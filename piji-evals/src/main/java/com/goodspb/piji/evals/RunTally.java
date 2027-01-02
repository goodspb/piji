package com.goodspb.piji.evals;

import com.goodspb.piji.agent.AgentEvent;
import com.goodspb.piji.agent.LlmMessage;
import com.goodspb.piji.ai.AssistantMessage;
import com.goodspb.piji.ai.Model;
import com.goodspb.piji.ai.ModelCost;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.session.CompactionEvent;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/** Adds up a run from its session's events, so a run that fails halfway still has its numbers. */
record RunTally(int turns, int toolCalls, int toolErrors, Usage usage, @Nullable AssistantMessage last) {

    static final RunTally EMPTY = new RunTally(0, 0, 0, Usage.EMPTY, null);

    RunTally with(AgentEvent event) {
        return switch (event) {
            case AgentEvent.MessageEnd(LlmMessage(AssistantMessage message)) ->
                    new RunTally(turns + 1, toolCalls, toolErrors, usage.plus(message.usage()), message);
            case AgentEvent.ToolExecutionStart start ->
                    new RunTally(turns, toolCalls + 1, toolErrors, usage, last);
            case AgentEvent.ToolExecutionEnd end when end.isError() ->
                    new RunTally(turns, toolCalls, toolErrors + 1, usage, last);
            default -> this;
        };
    }

    /** Summaries cost tokens too, and are not in the transcript. */
    RunTally with(CompactionEvent event) {
        return event instanceof CompactionEvent.End end && end.result() != null
                ? new RunTally(turns, toolCalls, toolErrors, usage.plus(end.result().usage()), last)
                : this;
    }

    RunRecord toRecord(Model model, Duration elapsed) {
        return new RunRecord(last == null ? null : last.stopReason(), last == null ? null : last.errorMessage(),
                last == null ? "" : last.text(), turns, toolCalls, toolErrors, usage,
                !model.cost().equals(ModelCost.FREE), elapsed);
    }
}
