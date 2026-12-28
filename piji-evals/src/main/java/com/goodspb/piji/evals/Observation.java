package com.goodspb.piji.evals;

import com.goodspb.piji.ai.StopReason;
import com.goodspb.piji.ai.Usage;
import com.goodspb.piji.coding.session.MessageJson;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The outcome of one run: scored, or errored when the run or its grader failed. An errored run says nothing about
 * the agent, so it is never counted as a zero.
 *
 * @param run which run
 * @param grade the grade, or {@code null} if the run errored
 * @param error what went wrong, or {@code null} if the run was scored
 * @param record what happened during the run
 */
public record Observation(PlannedRun run, @Nullable Grade grade, @Nullable String error, RunRecord record) {

    /** Checks that the run is either scored or errored. */
    public Observation {
        if ((grade == null) == (error == null)) {
            throw new IllegalArgumentException("A run is either scored or errored: " + run);
        }
    }

    /**
     * The line for {@code observations.jsonl}. Absent values are left out, so a missing cost cannot be read as 0.
     *
     * @return the JSON object
     */
    public ObjectNode toJson() {
        ObjectNode json = JsonNodeFactory.instance.objectNode();
        json.put("case", run.caseId()).put("variant", run.variant()).put("model", run.model()).put("run", run.run());
        json.put("outcome", grade == null ? "errored" : "scored");
        if (grade != null) {
            json.put("score", grade.score()).put("note", grade.note());
        }
        if (error != null) {
            json.put("error", error);
        }
        StopReason stopReason = record.stopReason();
        if (stopReason != null) {
            json.put("stopReason", MessageJson.stopReason(stopReason));
        }
        if (record.errorMessage() != null) {
            json.put("errorMessage", record.errorMessage());
        }
        json.put("turns", record.turns()).put("toolCalls", record.toolCalls())
                .put("toolErrors", record.toolErrors());
        json.set("tokens", tokens(record.usage()));
        if (record.priced()) {
            json.put("costUsd", record.usage().cost().total());
        }
        json.put("elapsedMs", record.elapsed().toMillis());
        return json;
    }

    static ObjectNode tokens(Usage usage) {
        return JsonNodeFactory.instance.objectNode()
                .put("input", usage.input())
                .put("output", usage.output())
                .put("cacheRead", usage.cacheRead())
                .put("cacheWrite", usage.cacheWrite())
                .put("total", usage.totalTokens());
    }
}
