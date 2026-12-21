package com.goodspb.piji.coding;

import org.jspecify.annotations.Nullable;

/**
 * The outcome of a shell command the user ran directly, as Pi's {@code BashResult}.
 *
 * @param output the output, stdout and stderr merged; the last lines when truncated
 * @param exitCode the exit code, or {@code null} when the command was cancelled
 * @param cancelled whether the command was cancelled
 * @param truncated whether the output was cut
 * @param fullOutputPath the file holding all output, when truncated and saved
 * @param fullOutputError why the full output could not be saved, when truncated
 */
public record BashResult(
        String output, @Nullable Integer exitCode, boolean cancelled, boolean truncated,
        @Nullable String fullOutputPath, @Nullable String fullOutputError) {}
