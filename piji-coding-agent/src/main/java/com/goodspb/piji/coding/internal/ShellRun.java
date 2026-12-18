package com.goodspb.piji.coding.internal;

import com.goodspb.piji.ai.CancellationToken;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Runs one shell command: stdout and stderr merged into one stream, stdin empty, the process tree killed on
 * timeout or cancellation. After the shell exits, output is read until the pipe closes or falls idle, so a
 * background process that keeps the pipe open does not hang the call, as Pi's {@code waitForChildProcess}.
 */
public final class ShellRun {

    /** How long the pipe may stay quiet after the shell exited before reading stops, as Pi. */
    static final long EXIT_IDLE_GRACE_MS = 100;

    private ShellRun() {}

    /** How a command ended. */
    public sealed interface Outcome {
        /**
         * The shell exited.
         *
         * @param exitCode its exit code; 128 plus the signal number when a signal killed it
         */
        record Exited(int exitCode) implements Outcome {}

        /** The timeout elapsed; the process tree was killed. */
        record TimedOut() implements Outcome {}

        /** The token was cancelled; the process tree was killed. */
        record Aborted() implements Outcome {}
    }

    /**
     * Runs a command and waits for it.
     *
     * @param shell the shell, run as {@code shell -c command}
     * @param command the command
     * @param cwd the working directory
     * @param timeoutMillis the timeout, or {@code null} for none
     * @param cancel kills the command when cancelled
     * @param output receives the output in chunks: the buffer and the number of bytes in it
     * @return how it ended
     * @throws IOException if the shell cannot be started
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public static Outcome run(Path shell, String command, Path cwd, @Nullable Long timeoutMillis,
            CancellationToken cancel, ChunkSink output) throws IOException, InterruptedException {
        if (cancel.isCancelled()) {
            return new Outcome.Aborted();
        }
        Process process = new ProcessBuilder(List.of(shell.toString(), "-c", command))
                .directory(cwd.toFile())
                .redirectErrorStream(true)
                .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                .start();
        var lastData = new AtomicLong(System.nanoTime());
        Thread reader = Thread.ofVirtual().name("piji-shell-output").start(
                () -> pump(process.getInputStream(), output, lastData));
        var registration = cancel.onCancel(() -> killTree(process));
        try {
            boolean exited = timeoutMillis == null
                    ? waitFor(process)
                    : process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
            if (!exited) {
                killTree(process);
                process.waitFor();
            }
            drain(reader, lastData);
            if (cancel.isCancelled()) {
                return new Outcome.Aborted();
            }
            return exited ? new Outcome.Exited(process.exitValue()) : new Outcome.TimedOut();
        } finally {
            registration.close();
            if (process.isAlive()) {
                killTree(process);
            }
        }
    }

    /** Receives output chunks. */
    @FunctionalInterface
    public interface ChunkSink {
        /**
         * Takes a chunk; the buffer is reused after the call returns.
         *
         * @param data the buffer
         * @param length the number of bytes in it
         */
        void accept(byte[] data, int length);
    }

    private static boolean waitFor(Process process) throws InterruptedException {
        process.waitFor();
        return true;
    }

    private static void pump(InputStream in, ChunkSink output, AtomicLong lastData) {
        byte[] buffer = new byte[8192];
        try (in) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                lastData.set(System.nanoTime());
                output.accept(buffer, read);
            }
        } catch (IOException e) {
            // The pipe broke or was closed: there is no more output to read.
        }
    }

    /** Waits for the reader to reach the end of the output, or for the output to fall idle. */
    private static void drain(Thread reader, AtomicLong lastData) throws InterruptedException {
        while (!reader.join(Duration.ofMillis(EXIT_IDLE_GRACE_MS))) {
            long idle = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastData.get());
            if (idle >= EXIT_IDLE_GRACE_MS) {
                return;
            }
        }
    }

    /**
     * Kills a process and its descendants. The descendants are listed first, because once the shell dies its
     * children are reparented and no longer found through it; the shell dies next, so it cannot start another
     * command.
     *
     * @param process the root process
     */
    public static void killTree(Process process) {
        List<ProcessHandle> descendants = process.descendants().toList();
        process.destroyForcibly();
        descendants.forEach(ProcessHandle::destroyForcibly);
    }
}
