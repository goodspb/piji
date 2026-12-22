package com.goodspb.piji.coding.internal;

import com.goodspb.piji.coding.extension.PijiExtension;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Finds extension jars and loads the {@link PijiExtension}s they declare in
 * {@code META-INF/services/com.goodspb.piji.coding.extension.PijiExtension}. Pi discovers TypeScript files in the
 * same places; piji discovers jars. Each jar gets its own class loader, whose parent is piji's, so a jar holds only
 * its own classes. A native image cannot load classes at run time, so it only reports the jars it skips.
 */
public final class ExtensionJars {

    /** Set by GraalVM in a native image. */
    private static final String NATIVE_IMAGE_PROPERTY = "org.graalvm.nativeimage.imagecode";
    private static final String JAR_SUFFIX = ".jar";

    private ExtensionJars() {}

    /**
     * Returns whether piji runs as a native image.
     *
     * @return {@code true} in a native image
     */
    public static boolean inNativeImage() {
        return System.getProperty(NATIVE_IMAGE_PROPERTY) != null;
    }

    /**
     * Finds the jars to load, as Pi's {@code discoverAndLoadExtensions}: the project's {@code .piji/extensions},
     * the global {@code extensions} directory, the paths from the settings, then the explicit paths. Without
     * discovery only the explicit paths are used. A directory stands for the jars directly in it, in
     * name order. A jar found twice is kept at its first place.
     *
     * @param cwd the working directory
     * @param agentDir the global configuration directory, normally {@code ~/.piji}
     * @param settingPaths the {@code extensions} paths from the settings, already resolved
     * @param cliPaths the explicit paths, such as the CLI's {@code -e} paths, resolved against {@code cwd}
     * @param discover whether to use the directories and the settings
     * @param warn receives a message for each path that is missing or is not a jar
     * @return the jars, in load order
     */
    public static List<Path> find(Path cwd, Path agentDir, List<Path> settingPaths, List<String> cliPaths,
            boolean discover, Consumer<String> warn) {
        var jars = new LinkedHashSet<Path>();
        if (discover) {
            jars.addAll(jarsIn(cwd.resolve(".piji").resolve("extensions"), warn));
            jars.addAll(jarsIn(agentDir.resolve("extensions"), warn));
            settingPaths.forEach(path -> jars.addAll(explicit(path, warn)));
        }
        cliPaths.forEach(path -> jars.addAll(explicit(cwd.resolve(path).normalize(), warn)));
        return List.copyOf(jars);
    }

    /**
     * Loads the extensions of each jar, in order. A jar that cannot be loaded, or one of whose extensions fails to
     * load, is skipped whole with a warning, and so is a jar that declares no extension.
     *
     * @param jars the jars, from {@link #find}
     * @param warn receives a message for each jar skipped
     * @return the extensions, jar by jar in declaration order
     */
    public static List<PijiExtension> load(List<Path> jars, Consumer<String> warn) {
        var extensions = new ArrayList<PijiExtension>();
        for (Path jar : jars) {
            extensions.addAll(loadJar(jar, warn));
        }
        return List.copyOf(extensions);
    }

    private static List<PijiExtension> loadJar(Path jar, Consumer<String> warn) {
        URLClassLoader loader;
        try {
            loader = new URLClassLoader("piji-extension:" + jar.getFileName(), new URL[] {jar.toUri().toURL()},
                    ExtensionJars.class.getClassLoader());
        } catch (MalformedURLException e) {
            warn.accept("Failed to load extension " + jar + ": " + e.getMessage());
            return List.of();
        }
        try {
            List<PijiExtension> found = provided(loader);
            if (found.isEmpty()) {
                warn.accept("No extensions found in " + jar);
                close(loader);
            }
            return found;
        } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
            warn.accept("Failed to load extension " + jar + ": " + message(e));
            close(loader);
            return List.of();
        }
    }

    /** The extensions the jar itself declares; those piji's own class path declares are not the jar's. */
    private static List<PijiExtension> provided(URLClassLoader loader) {
        var found = new ArrayList<PijiExtension>();
        ServiceLoader.load(PijiExtension.class, loader).stream()
                .filter(provider -> provider.type().getClassLoader() == loader)
                .forEach(provider -> found.add(provider.get()));
        return found;
    }

    /** A path from the settings or {@code -e}: a jar, or a directory of jars. */
    private static List<Path> explicit(Path path, Consumer<String> warn) {
        if (Files.isDirectory(path)) {
            return jarsIn(path, warn);
        }
        if (!Files.isRegularFile(path)) {
            warn.accept("Extension path not found: " + path);
            return List.of();
        }
        if (!path.getFileName().toString().endsWith(JAR_SUFFIX)) {
            warn.accept("Not an extension jar: " + path);
            return List.of();
        }
        return List.of(realPath(path));
    }

    /** The jars directly in a directory, in name order; none if it does not exist. */
    private static List<Path> jarsIn(Path dir, Consumer<String> warn) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(path -> path.getFileName().toString().endsWith(JAR_SUFFIX))
                    .filter(Files::isRegularFile)
                    .sorted()
                    .map(ExtensionJars::realPath)
                    .toList();
        } catch (IOException e) {
            warn.accept("Cannot list extensions in " + dir + ": " + e.getMessage());
            return List.of();
        }
    }

    /** The jar's real path, so that one jar reached twice is loaded once. */
    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static void close(URLClassLoader loader) {
        try {
            loader.close();
        } catch (IOException e) {
            // Nothing from the jar is in use; a failed close only keeps the file open.
        }
    }

    private static String message(Throwable error) {
        Throwable cause = error.getCause() != null && error.getMessage() == null ? error.getCause() : error;
        String message = cause.getMessage();
        return message == null ? cause.getClass().getName() : message;
    }
}
