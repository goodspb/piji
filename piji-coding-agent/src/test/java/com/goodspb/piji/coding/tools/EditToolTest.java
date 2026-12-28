package com.goodspb.piji.coding.tools;

import static com.goodspb.piji.coding.tools.TestContext.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.goodspb.piji.agent.ToolResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class EditToolTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private ToolResult edit(String path, String oldText, String newText) throws IOException {
        return edits(path, oldText, newText);
    }

    /** Runs the tool with a list of edits, given as old and new texts in turn. */
    private ToolResult edits(String path, String... texts) throws IOException {
        var args = JSON.createObjectNode().put("path", path);
        var list = args.putArray("edits");
        for (int i = 0; i < texts.length; i += 2) {
            list.addObject().put("oldText", texts[i]).put("newText", texts[i + 1]);
        }
        return new EditTool().execute("call-1", args, new TestContext(dir));
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text.replace('\'', '"'));
    }

    private Path file(String name, String content) throws IOException {
        return Files.writeString(dir.resolve(name), content);
    }

    private static String numbered(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> "l" + i + "\n").collect(Collectors.joining());
    }

    @Test
    void replacesUniqueTextAndReportsTheDiff() throws IOException {
        Path f = file("f.txt", numbered(10));

        ToolResult result = edit("f.txt", "l5\n", "L5\n");

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).isEqualTo("Successfully replaced 1 block(s) in f.txt.");
        assertThat(Files.readString(f)).isEqualTo(numbered(10).replace("l5\n", "L5\n"));
        assertThat(result.details().get("firstChangedLine").asInt()).isEqualTo(5);
        assertThat(result.details().get("diff").asString()).isEqualTo(String.join("\n",
                "  1 l1", "  2 l2", "  3 l3", "  4 l4", "- 5 l5", "+ 5 L5", "  6 l6", "  7 l7", "  8 l8", "  9 l9",
                "    ..."));
        assertThat(result.details().get("patch").asString()).isEqualTo(String.join("\n",
                "--- f.txt", "+++ f.txt", "@@ -1,9 +1,9 @@", " l1", " l2", " l3", " l4", "-l5", "+L5", " l6", " l7",
                " l8", " l9", ""));
    }

    @Test
    void reportsMissingAndAmbiguousText() throws IOException {
        file("f.txt", "a = 1\nb = 1\n");

        ToolResult missing = edit("f.txt", "c = 1", "c = 2");
        ToolResult twice = edit("f.txt", " = 1", " = 2");
        ToolResult same = edit("f.txt", "a = 1", "a = 1");

        assertThat(text(missing)).isEqualTo("Could not find the exact text in f.txt. The old text must match exactly"
                + " including all whitespace and newlines.");
        assertThat(text(twice)).isEqualTo("Found 2 occurrences of the text in f.txt. The text must be unique. Please"
                + " provide more context to make it unique.");
        assertThat(text(same)).startsWith("No changes made to f.txt.");
        assertThat(text(edit("f.txt", "", "x"))).isEqualTo("oldText must not be empty in f.txt.");
        assertThat(text(edit("nope.txt", "a", "b"))).isEqualTo("Could not edit file: nope.txt. File not found.");
        assertThat(missing.isError() && twice.isError() && same.isError()).isTrue();
        assertThat(Files.readString(dir.resolve("f.txt"))).isEqualTo("a = 1\nb = 1\n");
    }

    @Test
    void keepsCrlfLineEndingsAndTheByteOrderMark() throws IOException {
        Path f = file("win.txt", "\uFEFFone\r\ntwo\r\nthree\r\n");

        edit("win.txt", "two\nthree", "2\n3\n3.5");

        assertThat(Files.readString(f)).isEqualTo("\uFEFFone\r\n2\r\n3\r\n3.5\r\n");
    }

    @Test
    void fuzzyMatchesTrailingSpacesAndSmartQuotes() throws IOException {
        Path f = file("q.txt", "say(\u201Chi\u201D)   \nnext\n");

        ToolResult result = edit("q.txt", "say(\"hi\")\n", "say(\"hello\")\n");

        assertThat(result.isError()).isFalse();
        assertThat(Files.readString(f)).isEqualTo("say(\"hello\")\nnext\n");
    }

    @Test
    void appliesEveryEditToTheOriginalInAnyOrder() throws IOException {
        Path f = file("f.txt", numbered(30));

        // The first edit creates another "l2\n", which must not confuse the second.
        ToolResult result = edits("f.txt", "l29\n", "l2\n", "l2\n", "two\nmore\n", "l1\n", "");

        assertThat(text(result)).isEqualTo("Successfully replaced 3 block(s) in f.txt.");
        assertThat(Files.readString(f)).isEqualTo(numbered(30).replace("l29\n", "l2\n")
                .replaceFirst("l1\nl2\n", "two\nmore\n"));
        assertThat(result.details().get("firstChangedLine").asInt()).isEqualTo(1);
        assertThat(result.details().get("diff").asString()).contains("- 1 l1", "+ 2 more", "    ...",
                "-29 l29", "+29 l2");
        assertThat(result.details().get("patch").asString().lines().filter(line -> line.startsWith("@@"))).hasSize(2);
    }

    @Test
    void appliesNothingIfOneEditFails() throws IOException {
        Path f = file("f.txt", "one\ntwo\nthree\n");

        assertThat(text(edits("f.txt", "one", "1", "six", "6"))).isEqualTo("Could not find edits[1] in f.txt. The"
                + " oldText must match exactly including all whitespace and newlines. None of the edits were applied.");
        assertThat(text(edits("f.txt", "e\n", "E\n", "two", "2"))).isEqualTo("Found 2 occurrences of edits[0] in"
                + " f.txt. Each oldText must be unique. Please provide more context to make it unique. None of the"
                + " edits were applied.");
        assertThat(text(edits("f.txt", "two\nthree", "x", "one\ntwo", "y"))).isEqualTo("edits[1] and edits[0]"
                + " overlap in f.txt. Merge them into one edit or target disjoint regions. None of the edits were"
                + " applied.");
        assertThat(text(edits("f.txt", "one", "1", "", "x"))).startsWith("edits[1].oldText must not be empty");
        assertThat(text(edits("f.txt", "one", "one", "two", "two"))).startsWith("No changes made to f.txt.");
        assertThat(text(edits("f.txt"))).isEqualTo("edits must contain at least one replacement.");
        assertThat(edits("f.txt", "one", "1", "six", "6").isError()).isTrue();
        assertThat(Files.readString(f)).isEqualTo("one\ntwo\nthree\n");
    }

    @Test
    void adjacentEditsDoNotOverlap() throws IOException {
        Path f = file("f.txt", "one\ntwo\nthree\n");

        edits("f.txt", "two\n", "2\n", "one\n", "1\n");

        assertThat(Files.readString(f)).isEqualTo("1\n2\nthree\n");
    }

    @Test
    void severalEditsKeepMixedLineEndings() throws IOException {
        Path f = file("mixed.txt", "one\r\ntwo\nthree\r\nfour\nfive\r\n");

        edits("mixed.txt", "one", "1\n1.5", "four", "4\n4.5", "five\n", "5\n6\n");

        assertThat(Files.readString(f)).isEqualTo("1\r\n1.5\r\ntwo\nthree\r\n4\n4.5\n5\r\n6\r\n");
    }

    @Test
    void aFuzzyMatchKeepsTheLinesNoEditTouches() throws IOException {
        Path f = file("q.txt", "a \u201Cb\u201D c   \nkeep\u2014this  \nd e\u00A0f\nlast  \n");

        ToolResult result = edits("q.txt", "a \"b\"", "A", " c", " C", "e f\nlast", "E\nLAST");

        assertThat(text(result)).startsWith("Successfully replaced 3 block(s)");
        assertThat(Files.readString(f)).isEqualTo("A C\nkeep\u2014this  \nd E\nLAST\n");
    }

    @Test
    void acceptsTheShapesSomeModelsSendInstead() {
        JsonNode wanted = json("{'path': 'f', 'edits': [{'oldText': 'a', 'newText': 'b'}]}");
        var tool = new EditTool();
        JsonNode topLevel = json("{'path': 'f', 'oldText': 'a', 'newText': 'b'}");

        assertThat(tool.prepareArguments(wanted)).isEqualTo(wanted);
        assertThat(tool.prepareArguments(topLevel)).isEqualTo(wanted);
        assertThat(topLevel.has("oldText")).as("the arguments are not changed").isTrue();
        assertThat(tool.prepareArguments(json("{'path': 'f', 'edits': {'oldText': 'a', 'newText': 'b'}}")))
                .isEqualTo(wanted);
        for (JsonNode edits : List.of(wanted.get("edits"), wanted.get("edits").get(0))) {
            assertThat(tool.prepareArguments(JSON.createObjectNode().put("path", "f").put("edits", edits.toString())))
                    .isEqualTo(wanted);
        }
        assertThat(tool.prepareArguments(json("{'path': 'f', 'edits': [{'oldText': 'c', 'newText': 'd'}],"
                + " 'oldText': 'a', 'newText': 'b'}")).get("edits")).hasSize(2);
    }

    @Test
    void leavesArgumentsItCannotRepairForTheCheck() {
        for (String args : List.of("{'path': 'f', 'edits': 'a to b'}", "{'path': 'f', 'oldText': 'a'}", "{'path': 'f'}",
                "[]", "null")) {
            assertThat(new EditTool().prepareArguments(json(args))).as(args).isEqualTo(json(args));
        }
    }

    @Test
    void matchesTextOfOnlySpaces() throws IOException {
        Path f = file("s.txt", "a  b\nc d\n");

        ToolResult result = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> edit("s.txt", "  ", " "));
        ToolResult twice = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> edit("s.txt", " ", "_"));
        ToolResult missing = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> edit("s.txt", "    ", "_"));

        assertThat(result.isError()).isFalse();
        assertThat(text(twice)).startsWith("Found 2 occurrences of the text in s.txt.");
        assertThat(text(missing)).startsWith("Could not find the exact text in s.txt.");
        assertThat(Files.readString(f)).isEqualTo("a b\nc d\n");
    }

    @Test
    void refusesInvalidUtf8() throws IOException {
        Files.write(dir.resolve("latin1.txt"), new byte[] {'c', 'a', 'f', (byte) 0xe9});

        ToolResult result = edit("latin1.txt", "caf", "tea");

        assertThat(text(result)).isEqualTo("Could not edit file: latin1.txt. It is not valid UTF-8 text.");
        assertThat(Files.readAllBytes(dir.resolve("latin1.txt"))).hasSize(4);
        assertThat(new String(Files.readAllBytes(dir.resolve("latin1.txt")), StandardCharsets.ISO_8859_1))
                .isEqualTo("café");
    }
}
