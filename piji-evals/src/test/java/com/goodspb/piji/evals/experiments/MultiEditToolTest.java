package com.goodspb.piji.evals.experiments;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.TextContent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class MultiEditToolTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String ORIGINAL = "one\ntwo\nthree\nfour\n";

    @TempDir
    Path dir;

    private Path file;

    @BeforeEach
    void writeFile() throws IOException {
        file = Files.writeString(dir.resolve("f.txt"), ORIGINAL);
    }

    private ToolResult run(String args) throws IOException {
        JsonNode json = MAPPER.readTree(args.replace('\'', '"'));
        return new MultiEditTool().execute("call-1", json, new ToolContext() {
            @Override
            public CancellationToken cancel() {
                return CancellationToken.none();
            }

            @Override
            public void update(ToolResult partial) {}

            @Override
            public Path cwd() {
                return dir;
            }
        });
    }

    private static String text(ToolResult result) {
        return ((TextContent) result.content().getFirst()).text();
    }

    private void assertRejected(String args, String... parts) throws IOException {
        ToolResult result = run(args);
        assertThat(result.isError()).isTrue();
        assertThat(text(result)).contains(parts);
        assertThat(file).hasContent(ORIGINAL);
    }

    @Test
    void appliesEveryEditToTheOriginalInAnyOrder() throws IOException {
        // The first edit creates another "two", which must not confuse the second.
        ToolResult result = run("""
                {'path': 'f.txt', 'edits': [{'oldText': 'four', 'newText': 'two'},
                 {'oldText': 'two\\n', 'newText': 'TWO\\nand a half\\n'}, {'oldText': 'one\\n', 'newText': ''}]}""");

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).isEqualTo("Successfully replaced 3 block(s) in f.txt.");
        assertThat(Files.readString(file)).isEqualTo("TWO\nand a half\nthree\ntwo\n");
    }

    @Test
    void appliesNothingIfOneEditFails() throws IOException {
        assertRejected("""
                {'path': 'f.txt', 'edits': [{'oldText': 'one', 'newText': '1'}, {'oldText': 'six', 'newText': '6'}]}""",
                "edits[1]: Could not find the exact text in f.txt.", "None of the edits were applied.");
        assertRejected("""
                {'path': 'f.txt', 'edits': [{'oldText': 'o', 'newText': '0'}, {'oldText': 'one', 'newText': '1'}]}""",
                "edits[0]: Found 3 occurrences of the text in f.txt.");
        assertRejected("""
                {'path': 'f.txt', 'edits': [{'oldText': 'two\\nthree', 'newText': 'x'},
                 {'oldText': 'one\\ntwo', 'newText': 'y'}]}""", "edits[1] and edits[0] overlap in f.txt.");
        assertRejected("""
                {'path': 'none.txt', 'edits': [{'oldText': 'a', 'newText': 'b'}, {'oldText': 'c', 'newText': 'd'}]}""",
                "Could not edit file: none.txt. File not found.");
    }

    @Test
    void acceptsTheShapesSomeModelsSendInstead() throws IOException {
        for (String args : new String[] {
                "{'path': 'f.txt', 'edits': '[{\\'oldText\\': \\'one\\', \\'newText\\': \\'1\\'}]'}"
                        .replace("\\'", "\\\""),
                "{'path': 'f.txt', 'edits': {'oldText': 'one', 'newText': '1'}}",
                "{'path': 'f.txt', 'oldText': 'one', 'newText': '1'}"}) {
            writeFile();
            assertThat(run(args).isError()).as(args).isFalse();
            assertThat(file).hasContent("1\ntwo\nthree\nfour\n");
        }
    }

    @Test
    void explainsArgumentsItCannotRepair() throws IOException {
        assertRejected("{'path': 'f.txt', 'edits': 'one to two'}", "Validation failed for tool \"edit\"", "/edits");
        assertRejected("{'path': 'f.txt', 'edits': [{'oldText': 'one'}]}", "/edits/0/newText");
        assertRejected("{'path': 'f.txt'}", "/edits: required property is missing");
        assertRejected("{'path': 'f.txt', 'edits': []}", "at least one replacement");
    }

    @Test
    void keepsLineEndingsAndMatchesAsLooselyAsTheRealTool() throws IOException {
        Files.writeString(file, "one  \r\ntwo\r\nthree\r\n");
        ToolResult result = run("""
                {'path': 'f.txt', 'edits': [{'oldText': 'three', 'newText': '3\\n4'},
                 {'oldText': 'one\\ntwo', 'newText': '1\\n2'}]}""");
        assertThat(result.isError()).isFalse();
        assertThat(Files.readString(file)).isEqualTo("1\r\n2\r\n3\r\n4\r\n");
    }

    @Test
    void showsTheModelTheListButAcceptsAnyObject() {
        var tool = new MultiEditTool();
        assertThat(tool.definition().parameters().path("properties").has("edits")).isTrue();
        assertThat(tool.definition().name()).isEqualTo("edit");
        assertThat(tool.parameters().path("properties").has("edits")).isFalse();
    }
}
