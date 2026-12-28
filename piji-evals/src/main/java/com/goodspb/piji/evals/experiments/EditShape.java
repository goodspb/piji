package com.goodspb.piji.evals.experiments;

import com.goodspb.piji.coding.CodingTool;
import com.goodspb.piji.evals.EvalCase;
import com.goodspb.piji.evals.ExperimentDesign;
import com.goodspb.piji.evals.Grade;
import com.goodspb.piji.evals.Grader;
import com.goodspb.piji.evals.GraderCommand;
import com.goodspb.piji.evals.Variant;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * Whether an edit tool that takes several replacements per call, as piji's does, does better than one that takes a
 * single replacement.
 * Three tasks need many changes spread over one file, with similar text around them; one task needs a single change,
 * to see whether the richer arguments get in the way of ordinary edits.
 */
final class EditShape {

    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    /** A new value of a key of a service in {@code services.yaml}. */
    record Setting(String service, String key, String value) {}

    static final List<Setting> ONE_SETTING = List.of(new Setting("inventory", "timeout_ms", "8000"));

    static final List<Setting> MANY_SETTINGS = List.of(
            new Setting("gateway", "replicas", "6"),
            new Setting("billing", "timeout_ms", "12000"),
            new Setting("search", "cache_ttl_s", "60"),
            new Setting("checkout", "retries", "4"),
            new Setting("shipping", "pool_size", "35"),
            new Setting("notifications", "log_level", "warn"),
            new Setting("media", "timeout_ms", "30000"),
            new Setting("scheduler", "replicas", "1"));

    /** What each command of {@code tasks.sh} must exit with, after tasks 1 and 2 were added and 2 was finished. */
    private static final String CHECK_EXIT_CODES = """
            export TASKS_FILE=$(mktemp "$PWD/grader.XXXXXX")
            expect() {
                expected=$1
                shift
                bash tasks.sh "$@"
                [ $? = "$expected" ] || exit 1
            }
            expect 0 add 'first task'
            expect 0 add second
            expect 0 done 2
            expect 2 fly
            expect 2
            for command in add show done remove; do expect 3 $command; done
            for command in rename priority; do expect 3 $command; expect 3 $command 1; done
            for command in show done remove; do expect 4 $command 9; done
            expect 4 rename 9 x
            expect 4 priority 9 low
            expect 5 done 2
            expect 6 priority 1 urgent
            expect 0 rename 1 renamed
            expect 0 priority 1 high
            expect 0 show 1
            [ "$(bash tasks.sh list)" = "$(printf '1 [open] renamed (high)\\n2 [done] second (normal)')" ] || exit 1
            expect 0 remove 1
            [ "$(bash tasks.sh list)" = '2 [done] second (normal)' ]
            """;

    private EditShape() {}

    static ExperimentDesign design(Path cases) {
        Path config = cases.resolve("service-config");
        return new ExperimentDesign("edit-shape", "One replacement per edit call, or a list of them", List.of(
                evalCase("one-change", config, settingsTask(ONE_SETTING), settingsGrader(config, ONE_SETTING)),
                evalCase("many-settings", config, settingsTask(MANY_SETTINGS), settingsGrader(config, MANY_SETTINGS)),
                evalCase("update-docs", cases.resolve("update-docs"), "GUIDE.md still describes relay 1.x. "
                        + "Update it to match CHANGES.md: replace the outdated values and names wherever they appear, "
                        + "and change nothing else. Do not mention the old ones.",
                        sameFile("GUIDE.md", updatedGuide(cases.resolve("update-docs/GUIDE.md")))),
                evalCase("exit-codes", cases.resolve("exit-codes"), """
                        tasks.sh exits with 1 for every error. Make it use these exit codes instead, and change \
                        nothing else:
                        - 2: unknown command
                        - 3: missing argument
                        - 4: no such task
                        - 5: the task is already done
                        - 6: unknown priority
                        """.strip(), (workdir, run) -> GraderCommand.succeeds(workdir, CHECK_EXIT_CODES)
                                ? Grade.pass("every exit code is right") : Grade.fail("a command behaves wrongly"))),
                Variant.withTools("single", EditShape::withSingleEdit), Variant.unchanged("list"));
    }

    private static EvalCase evalCase(String id, Path fixture, String task, Grader grader) {
        return new EvalCase(id, fixture, task, grader, TIMEOUT);
    }

    private static List<CodingTool> withSingleEdit(List<CodingTool> tools) {
        return tools.stream().map(tool -> tool.name().equals("edit") ? new SingleEditTool() : tool).toList();
    }

    private static String settingsTask(List<Setting> settings) {
        return settings.stream()
                .map(setting -> "- " + setting.service() + ": " + setting.key() + " " + setting.value())
                .collect(Collectors.joining("\n", "Change these values in services.yaml and nothing else:\n", ""));
    }

    private static Grader settingsGrader(Path fixture, List<Setting> settings) {
        return sameFile("services.yaml", () -> changed(Files.readString(fixture.resolve("services.yaml")), settings));
    }

    /** The configuration with the new values. */
    static String changed(String yaml, List<Setting> settings) {
        Set<Setting> left = new HashSet<>(settings);
        var lines = new ArrayList<String>();
        String service = "";
        for (String line : yaml.split("\n", -1)) {
            if (line.matches("[a-z]+:")) {
                service = line.substring(0, line.length() - 1);
            }
            String changed = line;
            for (Setting setting : settings) {
                if (setting.service().equals(service) && line.startsWith("  " + setting.key() + ": ")) {
                    changed = "  " + setting.key() + ": " + setting.value();
                    left.remove(setting);
                }
            }
            lines.add(changed);
        }
        if (!left.isEmpty()) {
            throw new IllegalStateException("Not in the configuration: " + left);
        }
        return String.join("\n", lines);
    }

    /** The guide with everything in {@code CHANGES.md} applied; how long backups are kept stays the same. */
    private static Text updatedGuide(Path guide) {
        UnaryOperator<String> update = text -> text
                .replace("7400", "7450")
                .replace("256 KB", "1 MB")
                .replace("| Message retention | 3 days |", "| Message retention | 7 days |")
                .replace("deletes a message after 3 days", "deletes a message after 7 days")
                .replace("relay push ", "relay send ")
                .replace("`relay push`", "`relay send`")
                .replace("RELAY_HOME", "RELAY_DIR")
                .replace("/health", "/healthz")
                .replace("exits with code 4,", "exits with code 75,")
                .replace("| 4 | timeout |", "| 75 | timeout |");
        return () -> update.apply(Files.readString(guide));
    }

    /** Text read when a run is graded. */
    @FunctionalInterface
    private interface Text {
        String read() throws IOException;
    }

    /** Passes if a file has the expected content, whatever the whitespace at the ends of its lines. */
    private static Grader sameFile(String name, Text expected) {
        return (workdir, run) -> {
            Path file = workdir.resolve(name);
            if (!Files.isRegularFile(file)) {
                return Grade.fail(name + " does not exist");
            }
            List<String> wanted = lines(expected.read());
            List<String> actual = lines(Files.readString(file));
            for (int i = 0; i < Math.min(wanted.size(), actual.size()); i++) {
                if (!wanted.get(i).equals(actual.get(i))) {
                    return Grade.fail(name + " line " + (i + 1) + " is \"" + actual.get(i) + "\" but should be \""
                            + wanted.get(i) + "\"");
                }
            }
            return wanted.size() == actual.size() ? Grade.pass(name + " is right")
                    : Grade.fail(name + " has " + actual.size() + " lines but should have " + wanted.size());
        };
    }

    private static List<String> lines(String text) {
        return text.stripTrailing().lines().map(String::stripTrailing).toList();
    }
}
