package com.goodspb.piji.ai.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class SchemaTest {

    @Test
    void buildsObjectSchema() {
        var schema = Schema.object()
                .prop("path", Schema.string().desc("File to read"))
                .prop("limit", Schema.integer().defaultValue(100))
                .prop("tags", Schema.array(Schema.string()))
                .prop("mode", Schema.enumOf("a", "b"))
                .prop("force", Schema.bool().defaultValue(false))
                .prop("ratio", Schema.number())
                .required("path", "path")
                .build();

        assertThat(schema.toString()).isEqualTo("""
                {"type":"object","properties":{"path":{"type":"string","description":"File to read"},\
                "limit":{"type":"integer","default":100},"tags":{"type":"array","items":{"type":"string"}},\
                "mode":{"type":"string","enum":["a","b"]},"force":{"type":"boolean","default":false},\
                "ratio":{"type":"number"}},"required":["path"]}""");
    }

    @Test
    void isImmutable() {
        var base = Schema.object().prop("a", Schema.string());
        var extended = base.prop("b", Schema.string()).required("a");

        assertThat(base.build().path("properties").has("b")).isFalse();
        assertThat(base.build().has("required")).isFalse();
        assertThat(extended.build().path("properties").has("b")).isTrue();

        var built = base.build();
        ((tools.jackson.databind.node.ObjectNode) built).put("type", "string");
        assertThat(base.build().path("type").asString()).isEqualTo("object");
    }

    @Test
    void rejectsMisuse() {
        assertThatThrownBy(() -> Schema.string().prop("a", Schema.string()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> Schema.object().required("missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing");
        assertThatThrownBy(Schema::enumOf).isInstanceOf(IllegalArgumentException.class);
    }
}
