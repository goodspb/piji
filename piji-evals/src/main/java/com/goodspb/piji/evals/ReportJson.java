package com.goodspb.piji.evals;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Writes a {@link Report} for programs. */
final class ReportJson {

    private ReportJson() {}

    static ObjectNode of(Report report) {
        ObjectNode json = JsonNodeFactory.instance.objectNode();
        json.put("experiment", report.experiment()).put("control", report.control());
        if (report.treatment() != null) {
            json.put("treatment", report.treatment());
        }
        json.put("complete", report.complete());
        comparison(json.putObject("overall"), report.overall());
        ArrayNode cases = json.putArray("cases");
        for (Report.CaseComparison result : report.cases()) {
            comparison(cases.addObject().put("case", result.caseId()).put("model", result.model()),
                    result.comparison());
        }
        ArrayNode blocked = json.putArray("blocked");
        for (Report.Blocked pair : report.blocked()) {
            ArrayNode reasons = blocked.addObject().put("case", pair.caseId()).put("model", pair.model())
                    .put("run", pair.run()).putArray("reasons");
            pair.reasons().forEach(reasons::add);
        }
        ArrayNode totals = json.putArray("totals");
        report.totals().forEach(total -> total(totals.addObject(), total));
        return json;
    }

    private static void comparison(ObjectNode json, Report.Comparison result) {
        json.put("plannedPairs", result.planned()).put("completePairs", result.eligible());
        paired(json, "passRate", result.passRate());
        paired(json, "tokens", result.tokens());
        paired(json, "turns", result.turns());
        paired(json, "toolCalls", result.toolCalls());
        paired(json, "toolErrors", result.toolErrors());
        paired(json, "costUsd", result.costUsd());
        ArrayNode flags = json.putArray("flags");
        result.flags().forEach(flag -> flags.add(flag.label()));
    }

    private static void paired(ObjectNode json, String name, Report.@Nullable Paired paired) {
        if (paired == null) {
            return;
        }
        ObjectNode node = json.putObject(name).put("control", paired.control());
        if (paired.treatment() != null) {
            node.put("treatment", paired.treatment()).put("delta", paired.delta());
        }
        node.put("pairs", paired.pairs());
    }

    private static void total(ObjectNode json, Report.Total total) {
        json.put("variant", total.variant()).put("runs", total.runs()).put("errored", total.errored());
        json.set("tokens", Observation.tokens(total.usage()));
        if (total.pricedRuns() > 0) {
            json.put("costUsd", total.usage().cost().total());
        }
        json.put("pricedRuns", total.pricedRuns()).put("turns", total.turns()).put("toolCalls", total.toolCalls())
                .put("toolErrors", total.toolErrors())
                .put("elapsedMs", total.elapsed().toMillis());
    }
}
