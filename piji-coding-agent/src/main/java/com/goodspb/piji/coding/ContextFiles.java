package com.goodspb.piji.coding;

import com.goodspb.piji.coding.SystemPrompt.ContextFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Finds project instruction files such as {@code AGENTS.md}, a port of Pi's {@code loadProjectContextFiles}.
 * The global directory is searched first, then every directory from the filesystem root down to the working
 * directory, so files closer to the working directory come later and can refine earlier ones. Each directory
 * contributes at most one file, the first of {@link #CANDIDATES} that exists.
 */
public final class ContextFiles {

    /** The file names looked for in each directory, in order of preference. */
    public static final List<String> CANDIDATES =
            List.of("AGENTS.override.md", "AGENTS.md", "AGENTS.MD", "CLAUDE.md", "CLAUDE.MD");

    private ContextFiles() {}

    /**
     * Loads the context files for a working directory. A file seen twice, such as through a symbolic link, is
     * loaded once. A file that cannot be read is skipped and reported to {@code warnings}.
     *
     * @param cwd the working directory
     * @param agentDir the global configuration directory, normally {@code ~/.piji}
     * @param warnings receives one message per unreadable file
     * @return the files, global first, then from the root down to {@code cwd}
     */
    public static List<ContextFile> load(Path cwd, Path agentDir, Consumer<String> warnings) {
        var files = new ArrayList<ContextFile>();
        Set<Path> seen = new HashSet<>();
        Found global = fromDirectory(agentDir.toAbsolutePath().normalize(), warnings);
        if (global != null) {
            files.add(global.file());
            seen.add(global.key());
        }
        var ancestors = new ArrayList<ContextFile>();
        for (Path dir = cwd.toAbsolutePath().normalize(); dir != null; dir = dir.getParent()) {
            Found found = fromDirectory(dir, warnings);
            if (found != null && seen.add(found.key())) {
                ancestors.addFirst(found.file());
            }
        }
        files.addAll(ancestors);
        return List.copyOf(files);
    }

    private static @Nullable Found fromDirectory(Path dir, Consumer<String> warnings) {
        for (String name : CANDIDATES) {
            Path file = dir.resolve(name);
            if (!Files.isRegularFile(file)) {
                continue;
            }
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                if (content.startsWith("\uFEFF")) {
                    content = content.substring(1);
                }
                return new Found(key(file), new ContextFile(file.toString(), content));
            } catch (IOException e) {
                warnings.accept("Could not read " + file + ": " + e.getMessage());
            }
        }
        return null;
    }

    /** The real path, so a file reached through a link or in another case counts once. */
    private static Path key(Path file) {
        try {
            return file.toRealPath();
        } catch (IOException e) {
            return file;
        }
    }

    private record Found(Path key, ContextFile file) {}
}
