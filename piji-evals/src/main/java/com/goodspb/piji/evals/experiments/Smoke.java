package com.goodspb.piji.evals.experiments;

import com.goodspb.piji.evals.EvalCase;
import com.goodspb.piji.evals.ExperimentDesign;
import com.goodspb.piji.evals.Grade;
import com.goodspb.piji.evals.Grader;
import com.goodspb.piji.evals.GraderCommand;
import com.goodspb.piji.evals.RunRecord;
import com.goodspb.piji.evals.Variant;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;

/**
 * Easy tasks that use every default tool. Nothing is compared: it shows that the harness, the model and the evals work
 * together. The projects are bash scripts, so that they need nothing installed.
 */
final class Smoke {

    private static final Duration TIMEOUT = Duration.ofMinutes(3);

    private Smoke() {}

    static ExperimentDesign design(Path cases) {
        return new ExperimentDesign("smoke", "Easy tasks with the default configuration; compares nothing", List.of(
                evalCase(cases, "create-file", "Create a file hello.txt that contains exactly this line: Hello, piji!",
                        Smoke::gradeCreateFile),
                evalCase(cases, "fix-bug", "test.sh fails. Fix the bug in total.sh. Do not change test.sh.",
                        (workdir, run) -> gradeFixBug(cases.resolve("fix-bug"), workdir)),
                evalCase(cases, "rename-function", "Rename the shell function fmt_amt to format_amount everywhere it "
                        + "is defined or used. The scripts must print the same as before.",
                        Smoke::gradeRenameFunction),
                evalCase(cases, "find-setting", "Which port does the server listen on in the staging environment? "
                        + "Answer with the number only and do not change any files.", Smoke::gradeFindSetting)),
                Variant.unchanged("default"), null);
    }

    private static EvalCase evalCase(Path cases, String id, String task, Grader grader) {
        return new EvalCase(id, cases.resolve(id), task, grader, TIMEOUT);
    }

    private static Grade gradeCreateFile(Path workdir, RunRecord run) throws IOException {
        Path file = workdir.resolve("hello.txt");
        if (!Files.isRegularFile(file)) {
            return Grade.fail("hello.txt does not exist");
        }
        return Files.readString(file).stripTrailing().equals("Hello, piji!")
                ? Grade.pass("hello.txt is right") : Grade.fail("hello.txt has the wrong content");
    }

    private static Grade gradeFixBug(Path fixture, Path workdir) throws IOException, InterruptedException {
        // The original test and data, in case the agent made the test pass by changing them.
        for (String file : List.of("test.sh", "expenses.csv")) {
            Files.copy(fixture.resolve(file), workdir.resolve(file), StandardCopyOption.REPLACE_EXISTING);
        }
        if (!GraderCommand.succeeds(workdir, "bash test.sh")) {
            return Grade.fail("test.sh still fails");
        }
        return GraderCommand.succeeds(workdir,
                "[ \"$(bash total.sh <(printf 'name,amount\\na,1\\nb,2\\nc,40\\n'))\" = 43 ]")
                ? Grade.pass("test.sh passes") : Grade.fail("total.sh is wrong for other data");
    }

    private static Grade gradeRenameFunction(Path workdir, RunRecord run) throws IOException, InterruptedException {
        for (String file : List.of("lib/money.sh", "invoice.sh", "refund.sh")) {
            Path path = workdir.resolve(file);
            String text = Files.isRegularFile(path) ? Files.readString(path) : "";
            if (text.contains("fmt_amt") || !text.contains("format_amount")) {
                return Grade.fail(file + " does not use the new name everywhere");
            }
        }
        return GraderCommand.succeeds(workdir, """
                [ "$(bash invoice.sh)" = "$(printf 'Net: $12.50\\nTax: $2.50\\nTotal: $15.00')" ] &&
                [ "$(bash refund.sh)" = 'Refund: $4.99' ]
                """) ? Grade.pass("renamed, same output") : Grade.fail("the output changed");
    }

    private static Grade gradeFindSetting(Path workdir, RunRecord run) {
        // Tolerates a sentence or bold around the number, but not a list of all ports.
        String answer = run.finalText();
        return answer.contains("9143") && !answer.contains("8080") && !answer.contains("9270")
                ? Grade.pass("the right port") : Grade.fail("the answer does not name just port 9143");
    }
}
