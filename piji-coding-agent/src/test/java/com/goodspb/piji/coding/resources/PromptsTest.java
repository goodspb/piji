package com.goodspb.piji.coding.resources;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.coding.resources.ResourceDiagnostic.Kind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class PromptsTest {

    @TempDir
    Path root;

    private Path write(String relative, String content) throws Exception {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    private static Prompt prompt(String name, String content) {
        return new Prompt(name, "test", null, content, Path.of("/tmp/" + name + ".md"), ResourceSource.PATH);
    }

    static Stream<Arguments> substitutions() {
        return Stream.of(
                Arguments.of("Test: $ARGUMENTS", List.of("a", "b", "c"), "Test: a b c"),
                Arguments.of("Test: $@", List.of("a", "b", "c"), "Test: a b c"),
                Arguments.of("$ARGUMENTS", List.of("$1", "$ARGUMENTS"), "$1 $ARGUMENTS"),
                Arguments.of("$1 $2: $ARGUMENTS", List.of("arg100", "@user"), "arg100 @user: arg100 @user"),
                Arguments.of("$1 $2 $3 $4 $5", List.of("a", "b"), "a b   "),
                Arguments.of("$ARGUMENTS", List.of("日本語", "🎉", "café"), "日本語 🎉 café"),
                Arguments.of("$1 $2", List.of("line1\nline2", "tab\tthere"), "line1\nline2 tab\tthere"),
                Arguments.of("$1$2", List.of("a", "b"), "ab"),
                Arguments.of("$0", List.of("a", "b"), ""),
                Arguments.of("$1.5", List.of("a"), "a.5"),
                Arguments.of("pre$ARGUMENTS", List.of("a", "b"), "prea b"),
                Arguments.of("$ARGUMENTS", List.of("a", "", "c"), "a  c"),
                Arguments.of("$A $$ $ $ARGS", List.of("a"), "$A $$ $ $ARGS"),
                Arguments.of("$arguments $Arguments $ARGUMENTS", List.of("a", "b"), "$arguments $Arguments a b"),
                Arguments.of("Price: \\$100", List.of(), "Price: \\"),
                Arguments.of("$1: $@ ($ARGUMENTS)", List.of("first", "second", "third"),
                        "first: first second third (first second third)"),
                Arguments.of("Just plain text", List.of("a", "b"), "Just plain text"),
                Arguments.of("$99999999999999999999 x", List.of("a"), " x"),
                // Defaults.
                Arguments.of("List exactly ${1:-7} next steps", List.of(), "List exactly 7 next steps"),
                Arguments.of("${@:-all} / ${ARGUMENTS:-none}", List.of(), "all / none"),
                Arguments.of("${1:-x}", List.of("given"), "given"),
                Arguments.of("${1:-x}", List.of(""), "x"),
                Arguments.of("${1:-$2} ${2:-y}", List.of(), "$2 y"),
                Arguments.of("${1:-a b c}", List.of(), "a b c"),
                Arguments.of("${0:-zero}", List.of("a"), "zero"),
                // Slices.
                Arguments.of("${@:2}", List.of("a", "b", "c"), "b c"),
                Arguments.of("${@:2:1}", List.of("a", "b", "c"), "b"),
                Arguments.of("${@:5}|${@:2:0}|${@:2:99}", List.of("a", "b", "c"), "||b c"),
                Arguments.of("${@:0}", List.of("a", "b"), "a b"),
                Arguments.of("${@:1}", List.of("$1", "${@:2}"), "$1 ${@:2}"),
                Arguments.of("$1 then ${@:2} all $@", List.of("x", "y", "z"), "x then y z all x y z"));
    }

    @ParameterizedTest
    @MethodSource("substitutions")
    void substitutesLikePi(String content, List<String> args, String expected) {
        assertThat(Prompts.substitute(content, args)).isEqualTo(expected);
    }

    @Test
    void numberedPlaceholdersCanHaveSeveralDigits() {
        List<String> args = IntStream.range(0, 15).mapToObj(i -> "val" + i).toList();

        assertThat(Prompts.substitute("$10 $12 $15", args)).isEqualTo("val9 val11 val14");
    }

    static Stream<Arguments> argumentLines() {
        return Stream.of(
                Arguments.of("a b c", List.of("a", "b", "c")),
                Arguments.of("\"first arg\" second", List.of("first arg", "second")),
                Arguments.of("'single quoted' \"double\"", List.of("single quoted", "double")),
                Arguments.of("", List.of()),
                Arguments.of("  a   b\t\tc   ", List.of("a", "b", "c")),
                Arguments.of("\"\" '' x", List.of("", "", "x")),
                Arguments.of("\"line1\nline2\" second", List.of("line1\nline2", "second")),
                Arguments.of("label-2\n\nHere is #2.", List.of("label-2", "Here", "is", "#2.")),
                Arguments.of("\"quoted \\\"text\\\"\"", List.of("quoted \"text\"")),
                Arguments.of("'it\\'s here' next", List.of("it's here", "next")),
                Arguments.of("\"C:\\dir\\file\" '\\\\server\\share'", List.of("C:\\dir\\file", "\\\\server\\share")),
                Arguments.of("\"it's\" 'a\\\"b'", List.of("it's", "a\\\"b")),
                Arguments.of("say \\\"hi", List.of("say", "\\\"hi")),
                Arguments.of("why doesn't the user's cache work",
                        List.of("why", "doesn't", "the", "user's", "cache", "work")),
                Arguments.of("'tis the season", List.of("'tis", "the", "season")),
                Arguments.of("say \"hello world", List.of("say", "\"hello", "world")),
                Arguments.of("a '", List.of("a", "'")),
                Arguments.of("\"abc\\\"", List.of("\"abc\\\"")),
                Arguments.of("\"it's\" 'x", List.of("it's", "'x")));
    }

    @ParameterizedTest
    @MethodSource("argumentLines")
    void parsesArgumentsLikePi(String text, List<String> expected) {
        assertThat(Prompts.parseArgs(text)).isEqualTo(expected);
    }

    @Test
    void expandsACommandIntoItsPrompt() {
        List<Prompt> prompts = List.of(prompt("review", "Review $2. Focus: ${1:-correctness}."),
                prompt("arg-test", "- arg1: $1\n- rest: ${@:2}"),
                prompt("component", "Create a React component named $1 with features: $ARGUMENTS"));

        assertThat(Prompts.expand("/review \"\" src/index.ts", prompts))
                .isEqualTo("Review src/index.ts. Focus: correctness.");
        assertThat(Prompts.expand("/review '' src/index.ts", prompts))
                .isEqualTo("Review src/index.ts. Focus: correctness.");
        assertThat(Prompts.expand("/arg-test label-2\n\nHere is some description #2.", prompts))
                .isEqualTo("- arg1: label-2\n- rest: Here is some description #2.");
        assertThat(Prompts.expand("/arg-test\nlabel-2", prompts)).isEqualTo("- arg1: label-2\n- rest: ");
        assertThat(Prompts.expand("/component Button \"onClick handler\" \"disabled support\"", prompts))
                .isEqualTo("Create a React component named Button with features: Button onClick handler"
                        + " disabled support");
        assertThat(Prompts.expand("/review", prompts)).isEqualTo("Review . Focus: correctness.");
    }

    @Test
    void otherTextPassesThrough() {
        List<Prompt> prompts = List.of(prompt("review", "Review"));

        assertThat(Prompts.expand("review this", prompts)).isEqualTo("review this");
        assertThat(Prompts.expand("/unknown x", prompts)).isEqualTo("/unknown x");
        assertThat(Prompts.expand("/", prompts)).isEqualTo("/");
        assertThat(Prompts.expand(" /review", prompts)).isEqualTo(" /review");
    }

    @Test
    void loadsTheNameDescriptionAndArgumentHint() throws Exception {
        Path pr = write("prompts/pr.md", """
                ---
                description: Review PRs from URLs with structured issue and code analysis
                argument-hint: "<PR-URL>"
                ---
                You are given one or more GitHub PR URLs: $@""");
        write("prompts/plain.md", "\n\n   \nFirst line of a prompt without frontmatter, long enough to be cut off here.\nMore.");
        write("prompts/empty.md", "");
        write("prompts/notes.txt", "not a prompt");
        write("prompts/sub/nested.md", "Subdirectories are not searched.");

        var result = Prompts.fromDirectory(root.resolve("prompts"), ResourceSource.USER);

        assertThat(result.prompts()).extracting(Prompt::name).containsExactly("empty", "plain", "pr");
        Prompt first = result.prompts().get(2);
        assertThat(first).isEqualTo(new Prompt("pr", "Review PRs from URLs with structured issue and code analysis",
                "<PR-URL>", "You are given one or more GitHub PR URLs: $@", pr, ResourceSource.USER));
        assertThat(result.prompts().get(1).description())
                .isEqualTo("First line of a prompt without frontmatter, long enough to b...");
        assertThat(result.prompts().get(1).argumentHint()).isNull();
        assertThat(result.prompts().getFirst().description()).isEmpty();
        assertThat(result.diagnostics()).isEmpty();
    }

    @Test
    void invalidFrontmatterIsSkippedWithAWarning() throws Exception {
        Path bad = write("prompts/bad.md", "---\ndescription: [oops\n---\nBody");

        var result = Prompts.fromDirectory(root.resolve("prompts"), ResourceSource.USER);

        assertThat(result.prompts()).isEmpty();
        assertThat(result.diagnostics()).singleElement().satisfies(d -> {
            assertThat(d.path()).isEqualTo(bad);
            assertThat(d.message()).endsWith(" at line 1");
        });
    }

    @Test
    void explicitPathsWinOverTheProjectAndTheProjectOverTheUser() throws Exception {
        Path cwd = root.resolve("repo");
        Path user = write("home/.piji/prompts/review.md", "User review.");
        write("home/.piji/prompts/user-only.md", "User only.");
        Path project = write("repo/.piji/prompts/review.md", "Project review.");
        Path explicit = write("elsewhere/review.md", "Explicit review.");

        var result = Prompts.load(cwd, root.resolve("home/.piji"), List.of("../elsewhere/review.md", "missing"),
                true);

        assertThat(result.prompts()).extracting(Prompt::name, Prompt::content, Prompt::source).containsExactly(
                org.assertj.core.groups.Tuple.tuple("review", "Explicit review.", ResourceSource.PATH),
                org.assertj.core.groups.Tuple.tuple("user-only", "User only.", ResourceSource.USER));
        assertThat(result.diagnostics()).containsExactly(
                ResourceDiagnostic.warning("prompt path does not exist", cwd.resolve("missing")),
                new ResourceDiagnostic(Kind.COLLISION, "name \"/review\" collision", project, explicit),
                new ResourceDiagnostic(Kind.COLLISION, "name \"/review\" collision", user, explicit));
    }

    @Test
    void withoutDefaultsOnlyExplicitPathsLoad() throws Exception {
        Path cwd = root.resolve("repo");
        write("repo/.piji/prompts/project.md", "Project.");
        write("repo/mine/one.md", "One.");
        write("repo/notes.txt", "not markdown");

        var result = Prompts.load(cwd, root.resolve("home"), List.of("mine", "notes.txt", " "), false);

        assertThat(result.prompts()).extracting(Prompt::name).containsExactly("one");
        assertThat(result.diagnostics()).extracting(ResourceDiagnostic::message)
                .containsExactly("prompt path is not a markdown file");
    }
}
