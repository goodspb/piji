package com.goodspb.piji.ai.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.ai.internal.Json;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class SchemaValidatorTest {

    private static final JsonNode EDIT = Schema.object()
            .prop("path", Schema.string())
            .prop("limit", Schema.integer())
            .prop("ratio", Schema.number())
            .prop("force", Schema.bool())
            .prop("mode", Schema.enumOf("fast", "slow"))
            .prop("edits", Schema.array(Schema.object()
                    .prop("oldText", Schema.string())
                    .prop("newText", Schema.string())
                    .required("oldText", "newText")))
            .required("path")
            .build();

    private static JsonNode json(String text) {
        return Json.MAPPER.readTree(text);
    }

    private static List<String> errors(JsonNode schema, String value) {
        return SchemaValidator.validate(schema, json(value)).stream().map(ValidationError::toString).toList();
    }

    @Test
    void acceptsValidValue() {
        assertThat(errors(EDIT, """
                {"path":"a.txt","limit":3,"ratio":0.5,"force":true,"mode":"fast",
                 "edits":[{"oldText":"x","newText":"y"}],"extra":1}""")).isEmpty();
    }

    @Test
    void reportsTypeErrorsWithPaths() {
        assertThat(errors(EDIT, """
                {"path":1,"limit":1.5,"force":"yes","edits":[{"oldText":"x"},{"oldText":2,"newText":"y"}]}"""))
                .containsExactly(
                        "/path: expected string, got integer",
                        "/limit: expected integer, got number",
                        "/force: expected boolean, got string",
                        "/edits/0/newText: required property is missing",
                        "/edits/1/oldText: expected string, got integer");
    }

    @Test
    void reportsMissingRequiredAndWrongRoot() {
        assertThat(errors(EDIT, "{}")).containsExactly("/path: required property is missing");
        assertThat(errors(EDIT, "[]")).containsExactly("/: expected object, got array");
    }

    @Test
    void reportsErrorsInSchemaOrder() {
        var schema = Schema.object()
                .prop("a", Schema.number())
                .prop("b", Schema.number())
                .required("a", "b")
                .build();
        assertThat(errors(schema, """
                {"a":"one"}""")).containsExactly(
                        "/a: expected number, got string",
                        "/b: required property is missing");
    }

    @Test
    void reportsEnumMismatch() {
        assertThat(errors(EDIT, """
                {"path":"a","mode":"medium"}"""))
                .containsExactly("/mode: expected one of \"fast\", \"slow\", got \"medium\"");
    }

    @Test
    void integerAcceptsWholeDecimals() {
        assertThat(errors(EDIT, """
                {"path":"a","limit":3.0}""")).isEmpty();
    }

    @Test
    void ignoresUnknownKeywordsAndTypes() {
        var schema = json("""
                {"type":"object","additionalProperties":false,"minProperties":3,
                 "properties":{"a":{"type":"string","minLength":10,"pattern":"^x"},"b":{"anyOf":[]},"c":{"type":"weird"}}}""");
        assertThat(errors(schema, """
                {"a":"y","b":1,"c":[],"d":true}""")).isEmpty();
    }

    @Test
    void supportsTypeLists() {
        var schema = json("""
                {"type":"object","properties":{"a":{"type":["string","null"]}}}""");
        assertThat(errors(schema, """
                {"a":null}""")).isEmpty();
        assertThat(errors(schema, """
                {"a":1}""")).containsExactly("/a: expected string or null, got integer");
    }

    @Test
    void escapesPathSegments() {
        var schema = json("""
                {"type":"object","properties":{"a/b~c":{"type":"string"}}}""");
        assertThat(errors(schema, """
                {"a/b~c":1}""")).containsExactly("/a~1b~0c: expected string, got integer");
    }

    @Test
    void parseCoercesNearMisses() {
        var input = json("""
                {"path":42,"limit":"7","ratio":" 0.25 ","force":"TRUE","mode":"fast",
                 "edits":{"oldText":"x","newText":true}}""");

        var result = SchemaValidator.parse(EDIT, input);

        assertThat(result.errors()).isEmpty();
        assertThat(result.ok()).isTrue();
        assertThat(result.value().toString()).isEqualTo("""
                {"path":"42","limit":7,"ratio":0.25,"force":true,"mode":"fast",\
                "edits":[{"oldText":"x","newText":"true"}]}""");
        assertThat(input.path("limit").isString()).as("input unchanged").isTrue();
    }

    @Test
    void parseDropsNullForOptionalProperties() {
        var result = SchemaValidator.parse(EDIT, json("""
                {"path":"a","limit":null}"""));
        assertThat(result.ok()).isTrue();
        assertThat(result.value().has("limit")).isFalse();

        var required = SchemaValidator.parse(EDIT, json("""
                {"path":null}"""));
        assertThat(required.errors()).extracting(ValidationError::toString)
                .containsExactly("/path: expected string, got null");
    }

    @Test
    void parseKeepsNullWhenAllowed() {
        var schema = json("""
                {"type":"object","properties":{"a":{"type":["integer","null"]}}}""");
        var result = SchemaValidator.parse(schema, json("""
                {"a":null}"""));
        assertThat(result.value().toString()).isEqualTo("{\"a\":null}");
    }

    @Test
    void parseCoercesEnumByText() {
        var schema = json("""
                {"type":"object","properties":{"level":{"enum":["1","2"]},"n":{"enum":[1,2]}}}""");
        var result = SchemaValidator.parse(schema, json("""
                {"level":2,"n":"1"}"""));
        assertThat(result.ok()).isTrue();
        assertThat(result.value().toString()).isEqualTo("{\"level\":\"2\",\"n\":1}");
    }

    @Test
    void parseLeavesUncoercibleValuesForErrors() {
        var result = SchemaValidator.parse(EDIT, json("""
                {"path":"a","limit":"seven","ratio":"1.5.2","force":"maybe","edits":null}"""));
        assertThat(result.errors()).extracting(ValidationError::toString).containsExactly(
                "/limit: expected integer, got string",
                "/ratio: expected number, got string",
                "/force: expected boolean, got string");
        assertThat(result.value().has("edits")).as("optional null dropped").isFalse();
    }

    @Test
    void parseDoesNotTruncateFractionsToIntegers() {
        var result = SchemaValidator.parse(EDIT, json("""
                {"path":"a","limit":"2.5"}"""));
        assertThat(result.errors()).extracting(ValidationError::toString)
                .containsExactly("/limit: expected integer, got string");
    }
}
