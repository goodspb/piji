package com.goodspb.piji.evals;

import com.goodspb.piji.ai.Usage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/** Matches the outcomes with the plan and does the arithmetic of a {@link Report}. */
final class ReportBuilder {

    private final Experiment experiment;
    private final List<PlannedRun> plan;
    private final List<Observation> observations;
    private final Map<PlannedRun, List<Observation>> byRun;

    ReportBuilder(Experiment experiment, List<PlannedRun> plan, List<Observation> observations) {
        this.experiment = experiment;
        this.plan = plan;
        this.observations = observations;
        this.byRun = observations.stream().collect(Collectors.groupingBy(Observation::run));
        var planned = new HashSet<>(plan);
        for (Observation observation : observations) {
            if (!planned.contains(observation.run())) {
                throw new IllegalArgumentException("Not in the plan: " + observation.run());
            }
        }
    }

    /** One case with one model: the unit whose repetitions should agree. */
    private record Group(String caseId, String model) {}

    private record PairKey(Group group, int run) {}

    /** Both sides are scored. */
    private record Pair(Observation control, @Nullable Observation treatment) {}

    private record GroupResult(int planned, List<Pair> pairs) {}

    Report build() {
        var pairKeys = new LinkedHashSet<PairKey>();
        plan.forEach(run -> pairKeys.add(new PairKey(new Group(run.caseId(), run.model()), run.run())));
        var keysByGroup = pairKeys.stream()
                .collect(Collectors.groupingBy(PairKey::group, LinkedHashMap::new, Collectors.toList()));

        var blocked = new ArrayList<Report.Blocked>();
        var results = new LinkedHashMap<Group, GroupResult>();
        keysByGroup.forEach((group, keys) -> {
            var pairs = new ArrayList<Pair>();
            for (PairKey key : keys) {
                List<String> reasons = experiment.variants().stream()
                        .flatMap(variant -> problem(key, variant).stream()).toList();
                if (reasons.isEmpty()) {
                    pairs.add(pair(key));
                } else {
                    blocked.add(new Report.Blocked(group.caseId(), group.model(), key.run(), reasons));
                }
            }
            results.put(group, new GroupResult(keys.size(), pairs));
        });

        Variant treatment = experiment.treatment();
        return new Report(experiment.name(), experiment.control().name(),
                treatment == null ? null : treatment.name(),
                compare(List.copyOf(results.values())),
                results.entrySet().stream().map(entry -> new Report.CaseComparison(entry.getKey().caseId(),
                        entry.getKey().model(), compare(List.of(entry.getValue())))).toList(),
                blocked,
                experiment.variants().stream().map(this::total).toList());
    }

    private List<Observation> outcomes(PairKey key, Variant variant) {
        return byRun.getOrDefault(
                new PlannedRun(key.group().caseId(), variant.name(), key.group().model(), key.run()), List.of());
    }

    /** Why one side of a pair has no single score; empty if it has. */
    private List<String> problem(PairKey key, Variant variant) {
        List<Observation> outcomes = outcomes(key, variant);
        if (outcomes.isEmpty()) {
            return List.of(variant.name() + ": no result");
        }
        if (outcomes.size() > 1) {
            return List.of(variant.name() + ": " + outcomes.size() + " results");
        }
        String error = outcomes.getFirst().error();
        return error == null ? List.of() : List.of(variant.name() + ": " + error);
    }

    private Pair pair(PairKey key) {
        Variant treatment = experiment.treatment();
        return new Pair(outcomes(key, experiment.control()).getFirst(),
                treatment == null ? null : outcomes(key, treatment).getFirst());
    }

    private Report.Comparison compare(List<GroupResult> groups) {
        List<Pair> pairs = groups.stream().flatMap(group -> group.pairs().stream()).toList();
        int planned = groups.stream().mapToInt(GroupResult::planned).sum();
        Report.Paired passRate = pairs.size() == planned ? sum(pairs, o -> passed(o) ? 1 : 0) : null;
        return new Report.Comparison(planned, pairs.size(), passRate,
                sum(pairs, o -> o.record().usage().totalTokens()),
                sum(pairs, o -> o.record().turns()),
                sum(pairs, o -> o.record().toolCalls()),
                sum(pairs, o -> o.record().toolErrors()),
                // Both sides use the same model, so either both have a cost or neither has.
                sum(pairs.stream().filter(pair -> pair.control().record().priced()).toList(),
                        o -> o.record().usage().cost().total()),
                flags(passRate, groups));
    }

    private static Report.@Nullable Paired sum(List<Pair> pairs, ToDoubleFunction<Observation> value) {
        if (pairs.isEmpty()) {
            return null;
        }
        double control = 0;
        Double treatment = null;
        for (Pair pair : pairs) {
            control += value.applyAsDouble(pair.control());
            if (pair.treatment() != null) {
                treatment = (treatment == null ? 0 : treatment) + value.applyAsDouble(pair.treatment());
            }
        }
        return new Report.Paired(control, treatment, pairs.size());
    }

    private List<Report.Flag> flags(Report.@Nullable Paired passRate, List<GroupResult> groups) {
        var flags = new ArrayList<Report.Flag>();
        Double treatment = passRate == null ? null : passRate.treatmentSum();
        if (passRate != null && treatment != null) {
            double control = passRate.controlSum();
            if (treatment == control) {
                flags.add(Report.Flag.NO_LIFT);
                if (control == 0 || control == passRate.pairs()) {
                    flags.add(Report.Flag.SATURATED);
                }
            } else if (treatment < control) {
                flags.add(Report.Flag.WORSE);
            }
        }
        if (groups.stream().anyMatch(ReportBuilder::flaky)) {
            flags.add(Report.Flag.FLAKY);
        }
        if (experiment.runsPerVariant() == 1) {
            flags.add(Report.Flag.SINGLE_RUN);
        }
        return flags;
    }

    private static boolean flaky(GroupResult group) {
        return mixed(group.pairs(), pair -> passed(pair.control()))
                || mixed(group.pairs(), pair -> pair.treatment() != null && passed(pair.treatment()));
    }

    private static boolean mixed(List<Pair> pairs, Predicate<Pair> passed) {
        return pairs.stream().anyMatch(passed) && !pairs.stream().allMatch(passed);
    }

    private static boolean passed(Observation observation) {
        Grade grade = observation.grade();
        return grade != null && grade.passed();
    }

    private Report.Total total(Variant variant) {
        List<Observation> runs = observations.stream()
                .filter(observation -> observation.run().variant().equals(variant.name())).toList();
        List<RunRecord> records = runs.stream().map(Observation::record).toList();
        return new Report.Total(variant.name(), runs.size(),
                (int) runs.stream().filter(observation -> observation.error() != null).count(),
                (int) records.stream().filter(RunRecord::priced).count(),
                records.stream().map(RunRecord::usage).reduce(Usage.EMPTY, Usage::plus),
                records.stream().mapToInt(RunRecord::turns).sum(),
                records.stream().mapToInt(RunRecord::toolCalls).sum(),
                records.stream().mapToInt(RunRecord::toolErrors).sum(),
                records.stream().map(RunRecord::elapsed).reduce(Duration.ZERO, Duration::plus));
    }
}
