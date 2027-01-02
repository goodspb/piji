package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class MarkdownLinesTest {

    private static List<String> render(Theme theme, String... lines) {
        var markdown = new MarkdownLines(theme, () -> 20);
        return markdown.document(String.join("\n", lines));
    }

    @Test
    void headingsDropTheHashesUpToLevelTwoAndListsAndQuotesKeepTheirShape() {
        assertThat(render(Theme.PLAIN, "# Title", "## Part", "### Detail", "* one", "  2. two", "- [x] done",
                "> quoted", "---"))
                .containsExactly("Title", "Part", "### Detail", "- one", "  2. two", "- [x] done", "│ quoted",
                        "─".repeat(20));
    }

    @Test
    void codeBlocksKeepTheirFencesIndentTheirLinesAndAreNotStyled() {
        assertThat(render(Theme.PLAIN, "```java", "int **a** = 1;", "", "```", "after `code`"))
                .containsExactly("```java", "  int **a** = 1;", "  ", "```", "after code");
    }

    @Test
    void aFenceClosesOnlyOnTheSameMarkerAtLeastAsLong() {
        assertThat(render(Theme.PLAIN, "````", "```", "~~~", "````", "# out"))
                .containsExactly("```", "  ```", "  ~~~", "```", "out");
    }

    @Test
    void inlineSpansAreStyledAndCodeSpansAreLeftAlone() {
        var markdown = new MarkdownLines(Theme.ANSI, () -> 80);

        assertThat(markdown.inline("a **b** c")).isEqualTo("a \u001b[1mb\u001b[22m c");
        assertThat(markdown.inline("`**x**`")).isEqualTo("\u001b[38;5;140m**x**\u001b[39m");
        assertThat(markdown.inline("*it* and ~~gone~~")).isEqualTo("\u001b[3mit\u001b[23m and \u001b[9mgone\u001b[29m");
        var plain = new MarkdownLines(Theme.PLAIN, () -> 80);
        assertThat(plain.inline("[docs](https://x.dev) [https://y.dev](https://y.dev)"))
                .isEqualTo("docs (https://x.dev) https://y.dev");
    }

    @Test
    void aHeadingKeepsItsBoldAndColorAfterInnerSpans() {
        assertThat(render(Theme.ANSI, "## a **b** `c` d")).containsExactly("\u001b[38;5;172m\u001b[1ma "
                + "\u001b[1mb\u001b[22m\u001b[1m "
                + "\u001b[38;5;140mc\u001b[39m\u001b[38;5;172m d\u001b[22m\u001b[39m");
    }

    @Test
    void aTableIsHeldBackUntilItEndsAndThenDrawnInABox() {
        var markdown = new MarkdownLines(Theme.PLAIN, () -> 80);

        assertThat(markdown.render("| Name | What |")).isEmpty();
        assertThat(markdown.render("|:-----|-----:|")).isEmpty();
        assertThat(markdown.render("| `a` | **one** |")).isEmpty();
        assertThat(markdown.render("| long name |")).isEmpty();
        assertThat(markdown.render("")).containsExactly(
                "┌───────────┬──────┐",
                "│ Name      │ What │",
                "├───────────┼──────┤",
                "│ a         │ one  │",
                "├───────────┼──────┤",
                "│ long name │      │",
                "└───────────┴──────┘",
                "");
        assertThat(markdown.flush()).isEmpty();
    }

    @Test
    void linesWithPipesThatAreNotTablesStayAsTyped() {
        assertThat(render(Theme.PLAIN, "a | b", "c | d", "|---|", "```", "| a |", "|---|", "```", "x || y"))
                .containsExactly("a | b", "c | d", "|---|", "```", "  | a |", "  |---|", "```", "x || y");
    }

    @Test
    void unmatchedMarkersAndSnakeCaseStayAsTyped() {
        var markdown = new MarkdownLines(Theme.PLAIN, () -> 80);

        assertThat(markdown.inline("2 * 3 and a_b_c and **open")).isEqualTo("2 * 3 and a_b_c and **open");
    }
}
