package com.goodspb.piji.evals;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * The temporary directory of one run: a copy of the case's project, an empty home and a place for the session file.
 * It keeps runs apart and the user's own configuration out. It is not a security boundary: the agent's commands run
 * on this machine and can reach anything the user can.
 */
final class RunSandbox implements AutoCloseable {

    private final Path root;

    private RunSandbox(Path root) {
        this.root = root;
    }

    static RunSandbox create(Path fixture) throws IOException {
        // The real path: on macOS the temporary directory is behind a symlink, and the agent sees the real one.
        var sandbox = new RunSandbox(Files.createTempDirectory("piji-eval-").toRealPath());
        try {
            Files.createDirectory(sandbox.home());
            Files.createDirectory(sandbox.sessions());
            copyTree(fixture, sandbox.workdir());
            Files.writeString(sandbox.shell(), shellScript(sandbox.home()));
            Files.setPosixFilePermissions(sandbox.shell(), PosixFilePermissions.fromString("rwx------"));
            return sandbox;
        } catch (IOException | RuntimeException e) {
            sandbox.close();
            throw e;
        }
    }

    Path workdir() {
        return root.resolve("project");
    }

    Path home() {
        return root.resolve("home");
    }

    Path sessions() {
        return root.resolve("sessions");
    }

    /**
     * The shell for the bash tool: bash with the empty home and without API keys, which a command as harmless as
     * {@code env} would otherwise write into the session file.
     */
    Path shell() {
        return root.resolve("shell");
    }

    private static String shellScript(Path home) {
        return """
                #!/bin/bash
                for name in $(compgen -e); do
                    case "$name" in *_API_KEY|*_TOKEN|*_SECRET|*_PASSWORD) unset "$name" ;; esac
                done
                export HOME='%s'
                exec /bin/bash "$@"
                """.formatted(home);
    }

    private static void copyTree(Path from, Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                Files.createDirectory(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.copy(file, to.resolve(from.relativize(file).toString()), StandardCopyOption.COPY_ATTRIBUTES,
                        LinkOption.NOFOLLOW_LINKS);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Deletes the directory. Links are deleted, not followed. */
    @Override
    public void close() throws IOException {
        List<Path> paths;
        try (Stream<Path> tree = Files.walk(root)) {
            paths = tree.sorted(Comparator.reverseOrder()).toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }
}
