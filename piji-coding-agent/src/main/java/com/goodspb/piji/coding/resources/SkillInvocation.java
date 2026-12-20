package com.goodspb.piji.coding.resources;

import com.goodspb.piji.coding.internal.Frontmatter;
import com.goodspb.piji.coding.internal.Frontmatter.FrontmatterException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A skill run explicitly with {@code /skill:name [request]}: the skill's instructions sent as a user message,
 * followed by the request. A port of Pi's {@code _expandSkillCommand} and {@code parseSkillBlock}.
 *
 * <p>The message text is {@code <skill name="..." location="...">}, a line saying what relative references are
 * relative to, a blank line, the skill file's body without frontmatter, and {@code </skill>}; then, if there is a
 * request, a blank line and the request.
 *
 * @param name the skill's name
 * @param location the skill file's path, as written in the block
 * @param content the text inside the block
 * @param userMessage the request after the block, or {@code null} for none
 */
public record SkillInvocation(String name, String location, String content, @Nullable String userMessage) {

    /** The prefix of a skill command. */
    public static final String COMMAND_PREFIX = "/skill:";

    private static final Pattern BLOCK =
            Pattern.compile("^<skill name=\"([^\"]+)\" location=\"([^\"]+)\">\n(.*?)\n</skill>(?:\n\n(.+))?$",
                    Pattern.DOTALL);

    /**
     * Checks the required components.
     *
     * @param name the skill's name
     * @param location the skill file's path
     * @param content the text inside the block
     * @param userMessage the request, or {@code null}
     */
    public SkillInvocation {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(content, "content");
    }

    /**
     * Expands a skill command into the message the model gets. Text that is not a skill command, or that names
     * no known skill, is returned unchanged, as in Pi. The skill file is read now, so edits made after loading
     * count.
     *
     * @param text the typed text
     * @param skills the skills that can be run
     * @return the expanded text, or {@code text}
     * @throws UncheckedIOException if the skill's file cannot be read or its frontmatter is not valid YAML
     */
    public static String expand(String text, List<Skill> skills) {
        if (!text.startsWith(COMMAND_PREFIX)) {
            return text;
        }
        int space = text.indexOf(' ');
        String name = space == -1 ? text.substring(COMMAND_PREFIX.length())
                : text.substring(COMMAND_PREFIX.length(), space);
        String args = space == -1 ? "" : text.substring(space + 1).strip();
        Optional<Skill> found = skills.stream().filter(skill -> skill.name().equals(name)).findFirst();
        if (found.isEmpty()) {
            return text;
        }
        Skill skill = found.get();
        String body;
        try {
            body = Frontmatter.strip(Files.readString(skill.filePath(), StandardCharsets.UTF_8)).strip();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read skill " + skill.filePath() + ": " + e.getMessage(), e);
        } catch (FrontmatterException e) {
            throw new UncheckedIOException("Could not read skill " + skill.filePath() + ": " + e.getMessage(),
                    new IOException(e));
        }
        String block = "<skill name=\"" + skill.name() + "\" location=\"" + skill.filePath() + "\">\n"
                + "References are relative to " + skill.baseDir() + ".\n\n" + body + "\n</skill>";
        return args.isEmpty() ? block : block + "\n\n" + args;
    }

    /**
     * Recognizes a message that a skill command was expanded into.
     *
     * @param text a user message's text
     * @return the parts, or empty when the text is not such a message
     */
    public static Optional<SkillInvocation> parse(String text) {
        Matcher m = BLOCK.matcher(text);
        if (!m.matches()) {
            return Optional.empty();
        }
        String request = m.group(4) == null ? null : m.group(4).strip();
        return Optional.of(new SkillInvocation(m.group(1), m.group(2), m.group(3),
                request == null || request.isEmpty() ? null : request));
    }
}
