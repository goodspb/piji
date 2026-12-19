package com.goodspb.piji.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * The current git branch, read from {@code HEAD} as Pi's footer does: walk up from the working directory to a
 * {@code .git} directory, or a {@code .git} file pointing at one ({@code gitdir: ...}, as in a worktree).
 */
final class GitBranch {

    private static final String HEAD_REF = "ref: refs/heads/";
    private static final String GITDIR = "gitdir: ";

    private GitBranch() {}

    /**
     * Returns the branch checked out at or above a directory.
     *
     * @param cwd the working directory
     * @return the branch name, {@code detached} for a detached head, or empty outside a repository or when
     *     {@code HEAD} cannot be read
     */
    static Optional<String> of(Path cwd) {
        for (Path dir = cwd.toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path git = dir.resolve(".git");
            if (Files.isDirectory(git)) {
                return head(git.resolve("HEAD"));
            }
            if (Files.isRegularFile(git)) {
                return gitDir(dir, git).flatMap(gitDir -> head(gitDir.resolve("HEAD")));
            }
        }
        return Optional.empty();
    }

    private static Optional<Path> gitDir(Path dir, Path file) {
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8).strip();
            return content.startsWith(GITDIR)
                    ? Optional.of(dir.resolve(content.substring(GITDIR.length()).strip()))
                    : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static Optional<String> head(Path head) {
        try {
            String content = Files.readString(head, StandardCharsets.UTF_8).strip();
            return Optional.of(content.startsWith(HEAD_REF) ? content.substring(HEAD_REF.length()) : "detached");
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}
