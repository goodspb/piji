package com.goodspb.piji.coding;

import com.goodspb.piji.ai.ThinkingLevel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 */
public record Settings(
        @Nullable String defaultProvider,
        @Nullable String defaultModel,
        @Nullable ThinkingLevel defaultThinkingLevel,
        @Nullable List<String> defaultTools,
        @Nullable String shellPath,
        @Nullable String httpProxy) {

    /** No settings. */
    public static final Settings EMPTY = new Settings(null, null, null, null, null, null);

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
     */
    public Settings {
        defaultTools = defaultTools == null ? null : List.copyOf(defaultTools);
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
        ObjectNode project = read(cwd.resolve(".piji").resolve(FILE_NAME), warnings);
        return of(global, project, warnings);
    }

    /**
     * Merges two parsed settings objects.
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
                string(object(global), "httpProxy", warnings));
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
