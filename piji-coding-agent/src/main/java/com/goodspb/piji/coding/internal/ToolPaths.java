package com.goodspb.piji.coding.internal;

import java.net.URI;
import java.nio.file.Path;

/** Resolves the paths tools receive, as Pi's {@code resolvePath}. */
public final class ToolPaths {

    private ToolPaths() {}

    /**
     * Resolves a path: {@code ~} and {@code ~/...} expand to the home directory, {@code file://} URLs become
     * paths, and relative paths resolve against {@code cwd}.
     *
     * @param path the path the model gave
     * @param cwd the working directory
     * @return the absolute, normalized path
     * @throws IllegalArgumentException if the path is empty or not a valid path
     */
    public static Path resolve(String path, Path cwd) {
        if (path.isEmpty()) {
            throw new IllegalArgumentException("Path must not be empty");
        }
        Path home = Path.of(System.getProperty("user.home"));
        Path resolved;
        if (path.equals("~")) {
            resolved = home;
        } else if (path.startsWith("~/")) {
            resolved = home.resolve(path.substring(2));
        } else if (path.startsWith("file://")) {
            resolved = Path.of(URI.create(path));
        } else {
            resolved = cwd.resolve(path);
        }
        return resolved.toAbsolutePath().normalize();
    }
}
