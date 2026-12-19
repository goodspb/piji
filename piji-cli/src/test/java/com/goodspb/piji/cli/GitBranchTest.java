package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitBranchTest {

    @TempDir
    Path dir;

    @Test
    void theBranchIsReadFromHeadAboveTheDirectory() throws Exception {
        Files.createDirectories(dir.resolve(".git"));
        Files.writeString(dir.resolve(".git/HEAD"), "ref: refs/heads/feature/x\n");
        Path nested = Files.createDirectories(dir.resolve("a/b"));

        assertThat(GitBranch.of(nested)).contains("feature/x");
    }

    @Test
    void aDetachedHeadAndAWorktreeFileAreUnderstood() throws Exception {
        Path gitDir = Files.createDirectories(dir.resolve("repo.git/worktrees/w"));
        Files.writeString(gitDir.resolve("HEAD"), "0123456789abcdef\n");
        Path worktree = Files.createDirectories(dir.resolve("w"));
        Files.writeString(worktree.resolve(".git"), "gitdir: ../repo.git/worktrees/w\n");

        assertThat(GitBranch.of(worktree)).contains("detached");
    }

    @Test
    void outsideARepositoryThereIsNoBranch() {
        assertThat(GitBranch.of(dir)).isEmpty();
    }
}
