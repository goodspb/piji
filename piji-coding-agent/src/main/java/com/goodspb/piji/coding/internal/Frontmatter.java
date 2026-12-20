package com.goodspb.piji.coding.internal;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.snakeyaml.engine.v2.schema.CoreSchema;

/**
 * The YAML frontmatter of a Markdown file and the text after it, a port of Pi's {@code parseFrontmatter}.
 *
 * <p>The YAML is read with snakeyaml-engine using the YAML 1.2 core schema, as Pi's {@code yaml} package does, so
 * {@code true} is a boolean, {@code 1.0} a number and {@code yes} a string. Values are plain Java objects: strings,
 * booleans, numbers, lists, maps or {@code null}.
 *
 * @param fields the top-level keys in order; frontmatter that is not a mapping has none
 * @param body the text after the frontmatter, trimmed; the whole text when there is no frontmatter
 */
public record Frontmatter(Map<String, @Nullable Object> fields, String body) {

    /**
     * Wraps the fields in an unmodifiable map.
     *
     * @param fields the top-level keys
     * @param body the text after the frontmatter
     */
    public Frontmatter {
        fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    /**
     * Splits a file into frontmatter and body. Line endings become {@code \n} and a byte-order mark is dropped.
     * Frontmatter starts on a first line of {@code ---} and ends at the next line that starts with {@code ---};
     * without both there is none.
     *
     * @param content the file's text
     * @return the fields and the body
     * @throws FrontmatterException when the frontmatter is not valid YAML
     */
    public static Frontmatter parse(String content) {
        String text = content.startsWith("\uFEFF") ? content.substring(1) : content;
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        if (!text.startsWith("---")) {
            return new Frontmatter(Map.of(), text);
        }
        int end = text.indexOf("\n---", 3);
        if (end == -1) {
            return new Frontmatter(Map.of(), text);
        }
        String yaml = end <= 4 ? "" : text.substring(4, end);
        return new Frontmatter(load(yaml), text.substring(end + 4).strip());
    }

    /**
     * Returns the text after the frontmatter, as Pi's {@code stripFrontmatter} does.
     *
     * @param content the file's text
     * @return the body, trimmed
     * @throws FrontmatterException when the frontmatter is not valid YAML
     */
    public static String strip(String content) {
        return parse(content).body();
    }

    /**
     * Returns a field that is a string.
     *
     * @param key the field name
     * @return the value, or {@code null} when the field is missing or not a string
     */
    public @Nullable String string(String key) {
        return fields.get(key) instanceof String s ? s : null;
    }

    /**
     * Tells whether a field is the boolean {@code true}.
     *
     * @param key the field name
     * @return {@code true} only for a boolean {@code true}
     */
    public boolean isTrue(String key) {
        return Boolean.TRUE.equals(fields.get(key));
    }

    private static Map<String, @Nullable Object> load(String yaml) {
        // A new loader each time: Load keeps state between calls and is not thread-safe.
        var settings = LoadSettings.builder().setSchema(new CoreSchema()).setLabel("frontmatter").build();
        Object parsed;
        try {
            parsed = new Load(settings).loadFromString(yaml);
        } catch (MarkedYamlEngineException e) {
            throw new FrontmatterException(e.getProblem(), e.getProblemMark().map(Mark::getLine).orElse(0) + 1);
        } catch (YamlEngineException e) {
            throw new FrontmatterException(String.valueOf(e.getMessage()), 1);
        }
        var fields = new LinkedHashMap<String, @Nullable Object>();
        if (parsed instanceof Map<?, ?> map) {
            map.forEach((key, value) -> fields.put(String.valueOf(key), value));
        }
        return fields;
    }

    /** Frontmatter that is not valid YAML. */
    public static final class FrontmatterException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * Creates the exception.
         *
         * @param message what is wrong
         * @param line the 1-based line of the frontmatter where it is wrong
         */
        public FrontmatterException(String message, int line) {
            super(message + " at line " + line);
        }
    }
}
