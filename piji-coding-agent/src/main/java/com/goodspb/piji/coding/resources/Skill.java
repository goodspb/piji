package com.goodspb.piji.coding.resources;

import java.nio.file.Path;
import java.util.Objects;

/**
 * A skill: specialized instructions in a Markdown file that the model reads when a task calls for them, as in
 * Pi and the Agent Skills standard (https://agentskills.io). Only the name, description and location go into the
 * system prompt.
 *
 * @param name the name, from the frontmatter or else the parent directory's name
 * @param description what the skill does and when it applies, from the frontmatter
 * @param filePath the skill's Markdown file, normally {@code SKILL.md}
 * @param baseDir the directory relative paths in the skill are resolved against: the file's parent
 * @param source where the skill was found
 * @param disableModelInvocation {@code true} when the frontmatter sets {@code disable-model-invocation}: the skill
 *     is left out of the system prompt and runs only through its {@code /skill:name} command
 */
public record Skill(
        String name,
        String description,
        Path filePath,
        Path baseDir,
        Source source,
        boolean disableModelInvocation) {

    /** Where a skill was found. */
    public enum Source {
        /** The user's skills directory, {@code ~/.piji/skills}. */
        USER,
        /** The project's skills directory, {@code .piji/skills} under the working directory. */
        PROJECT,
        /** A path given explicitly, such as with {@code --skill}. */
        PATH
    }

    /**
     * Checks the components.
     *
     * @param name the name
     * @param description the description
     * @param filePath the Markdown file
     * @param baseDir the file's directory
     * @param source where it was found
     * @param disableModelInvocation whether it is left out of the system prompt
     */
    public Skill {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(filePath, "filePath");
        Objects.requireNonNull(baseDir, "baseDir");
        Objects.requireNonNull(source, "source");
    }
}
