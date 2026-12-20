package com.goodspb.piji.coding.resources;

import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A problem found while loading resources, a port of Pi's {@code ResourceDiagnostic}.
 *
 * @param kind what sort of problem it is
 * @param message what is wrong, without the path
 * @param path the file or directory it is about
 * @param winnerPath for a {@link Kind#COLLISION}, the file that was kept; otherwise {@code null}
 */
public record ResourceDiagnostic(Kind kind, String message, Path path, @Nullable Path winnerPath) {

    /** The sort of problem. */
    public enum Kind {
        /** The resource is loaded anyway, or skipped, and the problem is worth showing. */
        WARNING,
        /** Two resources have the same name; the first one found is kept and {@link #path} is skipped. */
        COLLISION
    }

    /**
     * Checks the required components.
     *
     * @param kind the sort of problem
     * @param message what is wrong
     * @param path the file or directory
     * @param winnerPath the file kept in a collision, or {@code null}
     */
    public ResourceDiagnostic {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(path, "path");
    }

    /**
     * Creates a warning.
     *
     * @param message what is wrong
     * @param path the file or directory
     * @return the diagnostic
     */
    public static ResourceDiagnostic warning(String message, Path path) {
        return new ResourceDiagnostic(Kind.WARNING, message, path, null);
    }

    /**
     * Formats the diagnostic as one line for a user, such as
     * {@code "Skill /a/SKILL.md: description is required"}.
     *
     * @param resource what was being loaded, such as {@code "Skill"}
     * @return the line
     */
    public String format(String resource) {
        return switch (kind) {
            case WARNING -> resource + " " + path + ": " + message;
            case COLLISION -> resource + " " + path + ": " + message + ", keeping " + winnerPath;
        };
    }
}
