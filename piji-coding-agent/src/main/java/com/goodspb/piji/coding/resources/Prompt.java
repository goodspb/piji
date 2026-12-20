package com.goodspb.piji.coding.resources;

import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A prompt: a Markdown file that {@code /name [args]} expands into a user message, with {@code $1}, {@code $@}
 * and similar placeholders replaced by the arguments. Unlike a skill, a prompt is not shown to the model; it only
 * saves typing.
 *
 * @param name the command name: the file name without {@code .md}
 * @param description shown in {@code /help}: the frontmatter's {@code description}, or else the body's first
 *     non-blank line, cut at 60 characters
 * @param argumentHint the frontmatter's {@code argument-hint}, such as {@code "<PR-URL>"} or
 *     {@code "[focus]"}; {@code null} for none
 * @param content the body without frontmatter, where the arguments are substituted
 * @param filePath the Markdown file
 * @param source where the prompt was found
 */
public record Prompt(
        String name,
        String description,
        @Nullable String argumentHint,
        String content,
        Path filePath,
        ResourceSource source) {

    /**
     * Checks the required components.
     *
     * @param name the command name
     * @param description the description
     * @param argumentHint the argument hint, or {@code null}
     * @param content the body
     * @param filePath the Markdown file
     * @param source where it was found
     */
    public Prompt {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(filePath, "filePath");
        Objects.requireNonNull(source, "source");
    }
}
