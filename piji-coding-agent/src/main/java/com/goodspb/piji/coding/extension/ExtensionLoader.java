package com.goodspb.piji.coding.extension;

import com.goodspb.piji.coding.Settings;
import com.goodspb.piji.coding.internal.ExtensionJars;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Finds and loads the extensions a session runs, as the piji CLI does: extension jars from the project's
 * {@code .piji/extensions}, the global {@code extensions} directory, the settings' paths and explicit paths, then
 * the settings' extension processes. A jar's extensions are found with {@link java.util.ServiceLoader}; a native
 * image cannot load classes at run time, so there jars are only reported as skipped. Processes work everywhere.
 */
public final class ExtensionLoader {

    private ExtensionLoader() {}

    /**
     * What was loaded.
     *
     * @param extensions the extensions, jars first, then processes, each in configuration order
     * @param skippedJars the jars found but not loaded because piji runs as a native image
     */
    public record Result(List<PijiExtension> extensions, List<Path> skippedJars) {

        /**
         * Copies the lists.
         *
         * @param extensions the extensions
         * @param skippedJars the skipped jars
         */
        public Result {
            extensions = List.copyOf(extensions);
            skippedJars = List.copyOf(skippedJars);
        }
    }

    /**
     * Loads the extensions. Without discovery only the explicit paths are used: no directories, no settings
     * entries, no processes. Processes start when a session registers them.
     *
     * @param cwd the working directory; processes receive it in {@code initialize}
     * @param agentDir the global configuration directory, normally {@code ~/.piji}
     * @param settings the settings, whose {@code extensions} entries add paths and processes
     * @param paths explicit jar or directory paths, resolved against {@code cwd}
     * @param discover whether to use the directories and the settings
     * @param warn receives a message for each path or jar that cannot be used
     * @return the extensions and the skipped jars
     */
    public static Result load(Path cwd, Path agentDir, Settings settings, List<String> paths, boolean discover,
            Consumer<String> warn) {
        List<Path> jars = ExtensionJars.find(cwd, agentDir, settings.extensionPaths(), paths, discover, warn);
        var extensions = new ArrayList<PijiExtension>();
        List<Path> skipped = List.of();
        if (ExtensionJars.inNativeImage()) {
            skipped = jars;
        } else {
            extensions.addAll(ExtensionJars.load(jars, warn));
        }
        if (discover) {
            settings.extensionProcesses().forEach(config -> extensions.add(new ProcessExtension(config, cwd)));
        }
        return new Result(extensions, skipped);
    }
}
