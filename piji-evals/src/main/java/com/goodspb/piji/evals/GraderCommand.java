package com.goodspb.piji.evals;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs scripts for graders. They may execute code the agent wrote, so they get no environment variables but
 * {@code PATH} and a home of their own, and are stopped when they take too long.
 */
public final class GraderCommand {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private GraderCommand() {}

    /**
     * Runs a bash script and tells whether it succeeded. Its output is discarded.
     *
     * @param workdir the directory to run it in, also its home
     * @param script the script
     * @param arguments {@code $1} and so on
     * @return whether it exited with 0; {@code false} if it was stopped after 30 seconds
     * @throws IOException if bash cannot be started
     * @throws InterruptedException if the thread is interrupted; the script is stopped then
     */
    public static boolean succeeds(Path workdir, String script, String... arguments)
            throws IOException, InterruptedException {
        return succeeds(TIMEOUT, workdir, script, arguments);
    }

    static boolean succeeds(Duration timeout, Path workdir, String script, String... arguments)
            throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("/bin/bash", "-c", script, "grader"));
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command).directory(workdir.toFile())
                .redirectInput(Redirect.from(Path.of("/dev/null").toFile()))
                .redirectOutput(Redirect.DISCARD).redirectError(Redirect.DISCARD);
        Map<String, String> environment = builder.environment();
        String path = environment.getOrDefault("PATH", "/usr/bin:/bin");
        environment.clear();
        environment.put("PATH", path);
        environment.put("HOME", workdir.toString());
        Process process = builder.start();
        try {
            return process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS) && process.exitValue() == 0;
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }
}
