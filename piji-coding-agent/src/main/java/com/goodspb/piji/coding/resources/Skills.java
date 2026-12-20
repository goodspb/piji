package com.goodspb.piji.coding.resources;

import com.goodspb.piji.coding.internal.Frontmatter;
import com.goodspb.piji.coding.internal.Frontmatter.FrontmatterException;
import com.goodspb.piji.coding.internal.ToolPaths;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Finds and validates skills, a port of Pi's {@code core/skills.ts}.
 *
 * <p>In a skills directory, a directory that holds a {@code SKILL.md} is one skill and is not searched further;
 * other directories are searched for one. Markdown files directly in the top directory are skills too, but only
 * those that have a description. Names and descriptions are checked against the Agent Skills standard: a problem
 * is a warning and the skill is loaded anyway, except that a skill without a description is skipped.
 */
public final class Skills {

    /** The longest name the standard allows. */
    public static final int MAX_NAME_LENGTH = 64;

    /** The longest description the standard allows. */
    public static final int MAX_DESCRIPTION_LENGTH = 1024;

    /** The file name that marks a skill's directory. */
    public static final String SKILL_FILE = "SKILL.md";

    private static final Pattern NAME = Pattern.compile("[a-z0-9-]+");

    private Skills() {}

    /**
     * The skills found and the problems met finding them.
     *
     * @param skills the skills, with unique names, in the order found
     * @param diagnostics the problems, collisions last
     */
    public record LoadResult(List<Skill> skills, List<ResourceDiagnostic> diagnostics) {

        /**
         * Copies the lists.
         *
         * @param skills the skills
         * @param diagnostics the problems
         */
        public LoadResult {
            skills = List.copyOf(skills);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /**
     * Loads the skills for a working directory. Explicit paths come first, then the project's
     * {@code .piji/skills}, then the user's {@code skills} directory under {@code agentDir}, so on a name
     * collision an explicit path wins over the project and the project over the user, as in Pi. A file reached
     * twice, such as through a symbolic link, is loaded once.
     *
     * @param cwd the working directory
     * @param agentDir the global configuration directory, normally {@code ~/.piji}
     * @param paths skill files or directories given explicitly; {@code ~} and relative paths are resolved
     *     against the home directory and {@code cwd}
     * @param includeDefaults whether to search the project and user directories
     * @return the skills and the problems
     */
    public static LoadResult load(Path cwd, Path agentDir, List<String> paths, boolean includeDefaults) {
        var collector = new Collector();
        for (String raw : paths) {
            if (raw.isBlank()) {
                continue;
            }
            Path path = ToolPaths.resolve(raw.strip(), cwd);
            if (!Files.exists(path)) {
                collector.diagnostics.add(ResourceDiagnostic.warning("skill path does not exist", path));
            } else if (Files.isDirectory(path)) {
                collector.add(fromDirectory(path, Skill.Source.PATH));
            } else if (Files.isRegularFile(path) && path.toString().endsWith(".md")) {
                collector.add(fromFile(path, Skill.Source.PATH));
            } else {
                collector.diagnostics.add(ResourceDiagnostic.warning("skill path is not a markdown file", path));
            }
        }
        if (includeDefaults) {
            Path workDir = cwd.toAbsolutePath().normalize();
            collector.add(fromDirectory(workDir.resolve(".piji").resolve("skills"), Skill.Source.PROJECT));
            collector.add(fromDirectory(agentDir.toAbsolutePath().normalize().resolve("skills"), Skill.Source.USER));
        }
        return collector.result();
    }

    /**
     * Loads the skills in one directory, as described on the class. A directory that does not exist has none.
     *
     * @param dir the directory
     * @param source where the skills count as found
     * @return the skills, sorted by path, and the problems
     */
    public static LoadResult fromDirectory(Path dir, Skill.Source source) {
        var skills = new ArrayList<Skill>();
        var diagnostics = new ArrayList<ResourceDiagnostic>();
        if (Files.isDirectory(dir)) {
            scan(dir, source, true, skills, diagnostics);
        }
        return new LoadResult(skills, diagnostics);
    }

    private static void scan(Path dir, Skill.Source source, boolean root, List<Skill> skills,
            List<ResourceDiagnostic> diagnostics) {
        Path skillFile = dir.resolve(SKILL_FILE);
        if (Files.isRegularFile(skillFile)) {
            LoadResult result = fromFile(skillFile, source);
            skills.addAll(result.skills());
            diagnostics.addAll(result.diagnostics());
            return;
        }
        List<Path> entries;
        try (Stream<Path> listing = Files.list(dir)) {
            entries = listing.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException | UncheckedIOException e) {
            diagnostics.add(ResourceDiagnostic.warning("could not list directory: " + e.getMessage(), dir));
            return;
        }
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if (name.startsWith(".") || name.equals("node_modules")) {
                continue;
            }
            if (Files.isDirectory(entry)) {
                scan(entry, source, false, skills, diagnostics);
            } else if (root && name.endsWith(".md") && Files.isRegularFile(entry)) {
                LoadResult result = fromFile(entry, source);
                skills.addAll(result.skills());
                diagnostics.addAll(result.diagnostics());
            }
        }
    }

    /**
     * Loads one skill file. A {@code SKILL.md} without a description, or whose frontmatter cannot be read, is
     * skipped with a warning; any other Markdown file without a description is skipped quietly.
     *
     * @param file the Markdown file
     * @param source where the skill counts as found
     * @return the skill, if any, and the problems
     */
    public static LoadResult fromFile(Path file, Skill.Source source) {
        Path absolute = file.toAbsolutePath().normalize();
        boolean declared = absolute.getFileName().toString().equals(SKILL_FILE);
        var diagnostics = new ArrayList<ResourceDiagnostic>();
        Frontmatter frontmatter;
        try {
            frontmatter = Frontmatter.parse(Files.readString(absolute, StandardCharsets.UTF_8));
        } catch (IOException | UncheckedIOException e) {
            diagnostics.add(ResourceDiagnostic.warning("could not read skill file: " + e.getMessage(), absolute));
            return new LoadResult(List.of(), diagnostics);
        } catch (FrontmatterException e) {
            if (declared) {
                diagnostics.add(ResourceDiagnostic.warning(e.getMessage(), absolute));
            }
            return new LoadResult(List.of(), diagnostics);
        }

        String description = frontmatter.string("description");
        boolean hasDescription = description != null && !description.isBlank();
        if (!declared && !hasDescription) {
            return new LoadResult(List.of(), diagnostics);
        }
        for (String error : descriptionErrors(description)) {
            diagnostics.add(ResourceDiagnostic.warning(error, absolute));
        }
        Path baseDir = absolute.getParent();
        String fromFrontmatter = frontmatter.string("name");
        String name = fromFrontmatter != null && !fromFrontmatter.isEmpty()
                ? fromFrontmatter : baseDir.getFileName().toString();
        for (String error : nameErrors(name)) {
            diagnostics.add(ResourceDiagnostic.warning(error, absolute));
        }
        if (!hasDescription) {
            return new LoadResult(List.of(), diagnostics);
        }
        var skill = new Skill(name, description, absolute, baseDir, source,
                frontmatter.isTrue("disable-model-invocation"));
        return new LoadResult(List.of(skill), diagnostics);
    }

    /**
     * Checks a name against the Agent Skills standard.
     *
     * @param name the name
     * @return one message per problem; empty when the name is valid
     */
    public static List<String> nameErrors(String name) {
        var errors = new ArrayList<String>();
        if (name.length() > MAX_NAME_LENGTH) {
            errors.add("name exceeds " + MAX_NAME_LENGTH + " characters (" + name.length() + ")");
        }
        if (!NAME.matcher(name).matches()) {
            errors.add("name contains invalid characters (must be lowercase a-z, 0-9, hyphens only)");
        }
        if (name.startsWith("-") || name.endsWith("-")) {
            errors.add("name must not start or end with a hyphen");
        }
        if (name.contains("--")) {
            errors.add("name must not contain consecutive hyphens");
        }
        return errors;
    }

    private static List<String> descriptionErrors(@Nullable String description) {
        if (description == null || description.isBlank()) {
            return List.of("description is required");
        }
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            return List.of("description exceeds " + MAX_DESCRIPTION_LENGTH + " characters ("
                    + description.length() + ")");
        }
        return List.of();
    }

    /** Merges results, keeping the first skill of each name and each real file. */
    private static final class Collector {

        private final Map<String, Skill> byName = new LinkedHashMap<>();
        private final Set<Path> realPaths = new HashSet<>();
        private final List<ResourceDiagnostic> diagnostics = new ArrayList<>();
        private final List<ResourceDiagnostic> collisions = new ArrayList<>();

        void add(LoadResult result) {
            diagnostics.addAll(result.diagnostics());
            for (Skill skill : result.skills()) {
                Path real = realPath(skill.filePath());
                if (realPaths.contains(real)) {
                    continue;
                }
                Skill existing = byName.get(skill.name());
                if (existing != null) {
                    collisions.add(new ResourceDiagnostic(ResourceDiagnostic.Kind.COLLISION,
                            "name \"" + skill.name() + "\" collision", skill.filePath(), existing.filePath()));
                } else {
                    byName.put(skill.name(), skill);
                    realPaths.add(real);
                }
            }
        }

        LoadResult result() {
            var all = new ArrayList<>(diagnostics);
            all.addAll(collisions);
            return new LoadResult(List.copyOf(byName.values()), all);
        }

        private static Path realPath(Path file) {
            try {
                return file.toRealPath();
            } catch (IOException e) {
                return file;
            }
        }
    }
}
