package com.goodspb.piji.ai;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SequencedMap;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Builders shared by the piji-ai tests. */
final class TestMessages {

    static final JsonMapper JSON = JsonMapper.builder().build();

    private TestMessages() {}

    static Tool tool(String name) {
        return new Tool(name, name + " tool", JSON.createObjectNode().put("type", "object"));
    }

    static Tool tool(String name, String description) {
        return new Tool(name, description, JSON.createObjectNode().put("type", "object"));
    }

    static SystemMessage system(String content, SequencedMap<String, @Nullable String> sections) {
        return new SystemMessage(content, sections, List.of(), List.of(), Instant.EPOCH);
    }

    static SystemMessage tools(List<Tool> added, List<String> removed) {
        return new SystemMessage("", new LinkedHashMap<>(), added, removed, Instant.EPOCH);
    }

    static SequencedMap<String, @Nullable String> sections(@Nullable String... namesAndValues) {
        var map = new LinkedHashMap<String, @Nullable String>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            String name = namesAndValues[i];
            if (name == null) {
                throw new IllegalArgumentException("section name must not be null");
            }
            map.put(name, namesAndValues[i + 1]);
        }
        return map;
    }

    static ObjectNode args(String key, String value) {
        return JSON.createObjectNode().put(key, value);
    }
}
