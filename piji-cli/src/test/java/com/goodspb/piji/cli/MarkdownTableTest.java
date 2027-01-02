package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class MarkdownTableTest {

    private static List<String> render(int width, String... lines) {
        return new MarkdownLines(Theme.PLAIN, () -> width).document(String.join("\n", lines));
    }

    @Test
    void wideCharactersAndEmojiCountAsTwoColumns() {
        assertThat(render(40, "| 名称 | ok |", "|---|---|", "| a | ✅ |", "| b | \u26a0\ufe0f |")).containsExactly(
                "┌──────┬────┐",
                "│ 名称 │ ok │",
                "├──────┼────┤",
                "│ a    │ ✅ │",
                "├──────┼────┤",
                "│ b    │ \u26a0\ufe0f │",
                "└──────┴────┘");
    }

    @Test
    void cellsWrapBetweenWordsAndWideCharactersToFitTheTerminal() {
        assertThat(render(21, "| id | text |", "|---|---|", "| 1 | one two three four |", "| 2 | 一二三四五六七八 |"))
                .containsExactly(
                        "┌────┬──────────────┐",
                        "│ id │ text         │",
                        "├────┼──────────────┤",
                        "│ 1  │ one two      │",
                        "│    │ three four   │",
                        "├────┼──────────────┤",
                        "│ 2  │ 一二三四五六 │",
                        "│    │ 七八         │",
                        "└────┴──────────────┘");
    }

    @Test
    void aWordLongerThanItsColumnIsBroken() {
        assertThat(render(10, "| a |", "|---|", "| abcdefgh |")).containsExactly(
                "┌────────┐", "│ a      │", "├────────┤", "│ abcdef │", "│ gh     │", "└────────┘");
    }

    @Test
    void aTableThatCannotFitStaysAsTyped() {
        assertThat(render(8, "| a | b |", "|---|---|", "| 1 | 2 |"))
                .containsExactly("| a | b |", "|---|---|", "| 1 | 2 |");
    }

    @Test
    void anEscapedPipeIsPartOfItsCell() {
        assertThat(MarkdownTable.cells("| a \\| b | `x \\| y` |  |")).containsExactly("a | b", "`x | y`", "");
    }

    @Test
    void anIndentedTableKeepsItsIndent() {
        assertThat(render(40, "  | a |", "  |---|", "  | b |"))
                .containsExactly("  ┌───┐", "  │ a │", "  ├───┤", "  │ b │", "  └───┘");
    }

    @Test
    void bordersArePlacedByColumnSoTheyDoNotDependOnHowWideTheTerminalDrawsEmoji() {
        List<String> lines = new MarkdownLines(Theme.ANSI, () -> 40)
                .document("  |a|b|\n  |-|-|\n  |\u26a0\ufe0f|x|\n  |\ud83d\udc68\u200d\ud83d\udcbb|y|");

        assertThat(lines.get(0)).isEqualTo("  ┌────┬───┐");
        assertThat(lines.get(3)).isEqualTo("  │ \u26a0\ufe0f\u001b[7G │ x\u001b[11G │");
        assertThat(lines.get(5)).isEqualTo("  │ \ud83d\udc68\u200d\ud83d\udcbb\u001b[7G │ y\u001b[11G │");
    }

    @Test
    void aWrappedStyleEndsBeforeTheBorderAndGoesOnInTheNextLine() {
        List<String> lines = new MarkdownLines(Theme.ANSI, () -> 9).document("|h|\n|-|\n|**one two**|");

        assertThat(lines.get(1)).isEqualTo("│ \u001b[1mh\u001b[0m\u001b[8G │");
        assertThat(lines.subList(3, 5))
                .containsExactly("│ \u001b[1mone\u001b[0m\u001b[8G │", "│ \u001b[1mtwo\u001b[0m\u001b[8G │");
    }
}
