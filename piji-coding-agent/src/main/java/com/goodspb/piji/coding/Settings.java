package com.goodspb.piji.coding;

import com.goodspb.piji.ai.ThinkingLevel;
import com.goodspb.piji.coding.extension.ProcessExtension;
import com.goodspb.piji.session.compaction.CompactionSettings;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The user's settings, a port of Pi's {@code SettingsManager} reading side. The global
 * {@code ~/.piji/settings.json} and the project's {@code .piji/settings.json} are merged: nested objects merge
 * key by key and project values win. {@code httpProxy} is read from the global file only.
 *
 * @param defaultProvider the provider of the model used when none is chosen, or {@code null}
 * @param defaultModel the id of that model, or {@code null}
 * @param defaultThinkingLevel the thinking level used when none is chosen, or {@code null}
 * @param defaultTools the merged {@code defaultTools} entries: tool names, or {@code +name} and {@code -name}
 *     modifiers; {@code null} when unset
 * @param shellPath the shell the bash tool runs, or {@code null} for the default
 * @param httpProxy the proxy for HTTP and HTTPS requests when the environment sets none, or {@code null}
 * @param compaction {@code compaction.enabled}, {@code compaction.reserveTokens} and
 *     {@code compaction.keepRecentTokens}, each falling back to Pi's default
 * @param extensionPaths the {@code extensions} entries that name a file or directory, global ones first; each
 *     global path is resolved against the global configuration directory and each project path against the
 *     project's {@code .piji} directory, as Pi does
 * @param extensionProcesses the {@code extensions} entries that are {@code {"command": [...]}} objects, global
 *     ones first; each runs in the directory of the file that names it
 */
public record Settings(
        @Nullable String defaultProvider,
        @Nullable String defaultModel,
        @Nullable ThinkingLevel defaultThinkingLevel,
        @Nullable List<String> defaultTools,
        @Nullable String shellPath,
        @Nullable String httpProxy,
        CompactionSettings compaction,
        List<Path> extensionPaths,
        List<ProcessExtension.Config> extensionProcesses) {

    /** No settings. */
    public static final Settings EMPTY =
            new Settings(null, null, null, null, null, null, CompactionSettings.DEFAULT, List.of(), List.of());

    /** The tools enabled when {@code defaultTools} does not change them, as in Pi. */
    public static final List<String> DEFAULT_TOOL_NAMES = List.of("read", "bash", "edit", "write");

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String FILE_NAME = "settings.json";

    /**
     * Copies the tool entries into an unmodifiable list.
     *
     * @param defaultProvider the default provider, or {@code null}
     * @param defaultModel the default model id, or {@code null}
     * @param defaultThinkingLevel the default thinking level, or {@code null}
     * @param defaultTools the {@code defaultTools} entries, or {@code null}
     * @param shellPath the shell, or {@code null}
     * @param httpProxy the proxy URL, or {@code null}
     * @param compaction the compaction settings
     * @param extensionPaths the extension files and directories
     * @param extensionProcesses the extension processes
     */
    public Settings {
        defaultTools = defaultTools == null ? null : List.copyOf(defaultTools);
        extensionPaths = List.copyOf(extensionPaths);
        extensionProcesses = List.copyOf(extensionProcesses);
    }

    /**
     * Loads and merges {@code agentDir/settings.json} and {@code cwd/.piji/settings.json}. A missing file counts
     * as empty. A file that cannot be read or parsed is skipped, and so is a field of the wrong type; each such
     * problem is reported to {@code warnings}.
     *
     * @param cwd the working directory
     * @param agentDir the global configuration directory, normally {@code ~/.piji}
     * @param warnings receives one message per problem
     * @return the merged settings
     */
    public static Settings load(Path cwd, Path agentDir, Consumer<String> warnings) {
        ObjectNode global = read(agentDir.resolve(FILE_NAME), warnings);
        Path projectDir = cwd.resolve(".piji");
        ObjectNode project = read(projectDir.resolve(FILE_NAME), warnings);
        Settings merged = of(global, project, warnings);
        var paths = new ArrayList<Path>();
        var processes = new ArrayList<ProcessExtension.Config>();
        extensions(global, agentDir, paths, processes, warnings);
        extensions(project, projectDir, paths, processes, warnings);
        return new Settings(merged.defaultProvider, merged.defaultModel, merged.defaultThinkingLevel,
                merged.defaultTools, merged.shellPath, merged.httpProxy, merged.compaction, paths, processes);
    }

    /**
     * Merges two parsed settings objects. Extensions need the files' directories, so only {@link #load} reads
     * them; here they are empty.
     *
     * @param global the global settings
     * @param project the project settings, which win
     * @param warnings receives one message per field of the wrong type
     * @return the merged settings
     */
    public static Settings of(JsonNode global, JsonNode project, Consumer<String> warnings) {
        ObjectNode merged = deepMerge(object(global), object(project));
        @Nullable List<String> tools = mergeTools(
                stringList(global, "defaultTools", warnings), stringList(project, "defaultTools", warnings));
        return new Settings(
                string(merged, "defaultProvider", warnings),
                string(merged, "defaultModel", warnings),
                thinking(merged, warnings),
                tools,
                string(merged, "shellPath", warnings),
                string(object(global), "httpProxy", warnings),
                compaction(merged, warnings),
                List.of(),
                List.of());
    }

    /**
     * Resolves {@code defaultTools} to tool names, as Pi does: plain names replace {@link #DEFAULT_TOOL_NAMES},
     * then {@code +name} adds a tool and {@code -name} removes one, in list order. Unset means the defaults; an
     * empty list means no tools.
     *
     * @return the enabled tool names, in order
     */
    public List<String> toolNames() {
        List<String> entries = defaultTools;
        if (entries == null) {
            return DEFAULT_TOOL_NAMES;
        }
        var plain = entries.stream().filter(entry -> !isModifier(entry)).toList();
        var names = new ArrayList<>(plain.isEmpty() && !entries.isEmpty() ? DEFAULT_TOOL_NAMES : plain);
        for (String entry : entries) {
            if (!isModifier(entry)) {
                continue;
            }
            String name = entry.substring(1);
            if (entry.startsWith("+") && !name.isEmpty() && !names.contains(name)) {
                names.add(name);
            } else if (entry.startsWith("-")) {
                names.remove(name);
            }
        }
        return List.copyOf(names);
    }

    private static ObjectNode read(Path file, Consumer<String> warnings) {
        if (!Files.isRegularFile(file)) {
            return JsonNodeFactory.instance.objectNode();
        }
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text.startsWith("\uFEFF")) {
                text = text.substring(1);
            }
            if (text.isBlank()) {
                return JsonNodeFactory.instance.objectNode();
            }
            JsonNode node = MAPPER.readTree(text);
            if (node instanceof ObjectNode object) {
                return object;
            }
            warnings.accept("Ignoring " + file + ": expected a JSON object");
        } catch (IOException | JacksonException e) {
            warnings.accept("Ignoring " + file + ": " + e.getMessage());
        }
        return JsonNodeFactory.instance.objectNode();
    }

    private static ObjectNode object(JsonNode node) {
        return node instanceof ObjectNode object ? object : JsonNodeFactory.instance.objectNode();
    }

    /** Pi's {@code deepMergeObjects}: objects merge recursively, any other override value replaces. */
    private static ObjectNode deepMerge(ObjectNode base, ObjectNode overrides) {
        ObjectNode result = base.deepCopy();
        for (Map.Entry<String, JsonNode> entry : overrides.properties()) {
            JsonNode baseValue = result.get(entry.getKey());
            JsonNode value = entry.getValue();
            result.set(entry.getKey(), baseValue instanceof ObjectNode baseObject && value instanceof ObjectNode o
                    ? deepMerge(baseObject, o)
                    : value.deepCopy());
        }
        return result;
    }

    /** Pi's {@code mergeDefaultTools}: a list of only modifiers is appended, any other list replaces. */
    private static @Nullable List<String> mergeTools(
            @Nullable List<String> base, @Nullable List<String> overrides) {
        if (overrides == null) {
            return base;
        }
        if (base == null || !overrides.stream().allMatch(Settings::isModifier)) {
            return overrides;
        }
        var merged = new ArrayList<>(base);
        merged.addAll(overrides);
        return merged;
    }

    private static boolean isModifier(String entry) {
        return entry.startsWith("+") || entry.startsWith("-");
    }

    private static @Nullable String string(JsonNode settings, String field, Consumer<String> warnings) {
        JsonNode value = settings.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            warnings.accept("Ignoring setting " + field + ": expected a string");
            return null;
        }
        String text = value.asString().trim();
        return text.isEmpty() ? null : text;
    }

    private static @Nullable List<String> stringList(JsonNode settings, String field, Consumer<String> warnings) {
        JsonNode value = settings.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        boolean valid = value.isArray();
        var list = new ArrayList<String>();
        for (JsonNode item : value) {
            valid &= item.isString();
            list.add(item.asString("").trim());
        }
        if (!valid) {
            warnings.accept("Ignoring setting " + field + ": expected a list of tool names");
            return null;
        }
        return list;
    }

    /**
     * Reads the {@code extensions} entries of one file: a string is a path, resolved against the file's
     * directory; an object with a {@code command} list is a process that runs in that directory. Other entries
     * are skipped with a warning.
     */
    private static void extensions(JsonNode settings, Path baseDir, List<Path> paths,
            List<ProcessExtension.Config> processes, Consumer<String> warnings) {
        JsonNode value = settings.get("extensions");
        if (value == null || value.isNull()) {
            return;
        }
        if (!value.isArray()) {
            warnings.accept("Ignoring setting extensions: expected a list");
            return;
        }
        for (JsonNode item : value) {
            if (item.isObject()) {
                processCommand(item).ifPresentOrElse(
                        command -> processes.add(new ProcessExtension.Config(command, baseDir)),
                        () -> warnings.accept(
                                "Ignoring an extensions entry: command must be a non-empty list of strings"));
                continue;
            }
            String text = item.isString() ? item.asString().trim() : "";
            if (text.isEmpty()) {
                warnings.accept("Ignoring an extensions entry: expected a path or an object with a command");
                continue;
            }
            paths.add(baseDir.resolve(expandHome(text)).normalize());
        }
    }

    /** The {@code command} of a process entry, if it is a non-empty list of non-blank strings. */
    private static Optional<List<String>> processCommand(JsonNode entry) {
        JsonNode command = entry.path("command");
        if (!command.isArray() || command.isEmpty()) {
            return Optional.empty();
        }
        var parts = new ArrayList<String>();
        for (JsonNode part : command) {
            if (!part.isString() || part.asString().isBlank()) {
                return Optional.empty();
            }
            parts.add(part.asString());
        }
        return Optional.of(parts);
    }

    /** A leading {@code ~} is the user's home directory, as in Pi's path settings. */
    private static String expandHome(String path) {
        if (path.equals("~") || path.startsWith("~/")) {
            return System.getProperty("user.home") + path.substring(1);
        }
        return path;
    }

    /** Pi's {@code getCompactionSettings}, without per-model overrides; a bad value warns and keeps the default. */
    private static CompactionSettings compaction(JsonNode settings, Consumer<String> warnings) {
        JsonNode node = settings.path("compaction");
        CompactionSettings defaults = CompactionSettings.DEFAULT;
        if (node.isMissingNode() || node.isNull()) {
            return defaults;
        }
        if (!node.isObject()) {
            warnings.accept("Ignoring setting compaction: expected an object");
            return defaults;
        }
        boolean enabled = defaults.enabled();
        JsonNode value = node.get("enabled");
        if (value != null && !value.isNull()) {
            if (value.isBoolean()) {
                enabled = value.booleanValue();
            } else {
                warnings.accept("Ignoring setting compaction.enabled: expected true or false");
            }
        }
        return new CompactionSettings(enabled,
                tokens(node, "reserveTokens", defaults.reserveTokens(), warnings),
                tokens(node, "keepRecentTokens", defaults.keepRecentTokens(), warnings));
    }

    private static int tokens(JsonNode compaction, String field, int fallback, Consumer<String> warnings) {
        JsonNode value = compaction.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            warnings.accept("Ignoring setting compaction." + field + ": expected a non-negative integer");
            return fallback;
        }
        return value.intValue();
    }

    private static @Nullable ThinkingLevel thinking(JsonNode settings, Consumer<String> warnings) {
        String value = string(settings, "defaultThinkingLevel", warnings);
        if (value == null) {
            return null;
        }
        try {
            return ThinkingLevel.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            warnings.accept("Ignoring setting defaultThinkingLevel: unknown level " + value);
            return null;
        }
    }
}
