package com.goodspb.piji.evals;

import com.goodspb.piji.ai.ModelRegistry;
import com.goodspb.piji.ai.PijiAi;
import com.goodspb.piji.evals.experiments.Experiments;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.ProcessBuilder.Redirect;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/** The entry point. Runs in the root of the repository. */
public final class Main {

    private static final int CLEANUP_SECONDS = 10;

    private Main() {}

    /**
     * Runs an experiment and exits with 0 if every run has a score, 1 if not, and 130 when stopped by Ctrl+C.
     *
     * @param args the command line
     */
    public static void main(String[] args) {
        var out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        var err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
        Path root = Path.of("").toAbsolutePath();
        var cli = new EvalCli(new EvalCli.Environment(
                root.resolve(".eval"),
                Path.of(System.getProperty("user.home"), ".piji"),
                Experiments.all(root.resolve("piji-evals/cases")),
                PijiAi.builder().builtIns(PijiAi.httpClient(System::getenv)).build(),
                ModelRegistry.builtIn(),
                new ResultsDirectory.Build(System.getProperty("piji.version", "unknown"), commit(root)),
                Clock.systemUTC(), out, err));

        var finished = new CountDownLatch(1);
        Thread main = Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // Ctrl+C: let the current run stop its commands and delete its temporary directory.
            if (finished.getCount() > 0) {
                main.interrupt();
                try {
                    finished.await(CLEANUP_SECONDS, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "piji-evals-interrupt"));

        int code = cli.run(List.of(args));
        finished.countDown();
        System.exit(code);
    }

    /** The current commit, marked if files have changed since; {@code null} if git cannot tell. */
    private static @Nullable String commit(Path root) {
        try {
            var process = new ProcessBuilder("git", "describe", "--always", "--dirty", "--abbrev=40", "--exclude=*")
                    .directory(root.toFile()).redirectError(Redirect.DISCARD).start();
            String commit = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            return process.waitFor() == 0 && !commit.isEmpty() ? commit : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
