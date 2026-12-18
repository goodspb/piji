package com.goodspb.piji.coding.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class LineDiffTest {

    @Test
    void scriptsAreMinimalAndRebuildBothTexts() {
        var random = new Random(7);
        for (int round = 0; round < 300; round++) {
            List<String> a = randomLines(random);
            List<String> b = randomLines(random);

            List<LineDiff.Op> ops = LineDiff.script(a, b);

            var rebuiltA = new ArrayList<String>();
            var rebuiltB = new ArrayList<String>();
            int changes = 0;
            for (LineDiff.Op op : ops) {
                if (op.kind() != LineDiff.Kind.INSERT) {
                    rebuiltA.add(op.line());
                }
                if (op.kind() != LineDiff.Kind.DELETE) {
                    rebuiltB.add(op.line());
                }
                changes += op.kind() == LineDiff.Kind.EQUAL ? 0 : 1;
            }
            assertThat(rebuiltA).isEqualTo(a);
            assertThat(rebuiltB).isEqualTo(b);
            assertThat(changes).isEqualTo(a.size() + b.size() - 2 * lcs(a, b));
        }
    }

    @Test
    void patchMarksAMissingFinalNewline() {
        LineDiff diff = LineDiff.of("f", "a\nb", "a\nc");

        assertThat(diff.patch()).isEqualTo(String.join("\n",
                "--- f", "+++ f", "@@ -1,2 +1,2 @@", " a", "-b", "\\ No newline at end of file", "+c",
                "\\ No newline at end of file", ""));
        assertThat(diff.diff()).isEqualTo(String.join("\n", " 1 a", "-2 b", "+2 c"));
    }

    @Test
    void distantChangesGetSeparateHunksAndOneSkipMarker() {
        var old = new StringBuilder();
        for (int i = 1; i <= 30; i++) {
            old.append("line ").append(i).append('\n');
        }
        String changed = old.toString().replace("line 3\n", "LINE 3\n").replace("line 25\n", "LINE 25\n");

        LineDiff diff = LineDiff.of("f", old.toString(), changed);

        assertThat(diff.patch()).contains("@@ -1,7 +1,7 @@").contains("@@ -21,9 +21,9 @@");
        assertThat(diff.diff().lines().filter(line -> line.trim().equals("...")).count()).isEqualTo(2);
        assertThat(diff.firstChangedLine()).isEqualTo(3);
    }

    @Test
    void insertionIntoAnEmptyTextStartsAtZero() {
        assertThat(LineDiff.of("f", "", "new\n").patch()).isEqualTo("--- f\n+++ f\n@@ -0,0 +1,1 @@\n+new\n");
    }

    private static List<String> randomLines(Random random) {
        var lines = new ArrayList<String>();
        int size = random.nextInt(12);
        for (int i = 0; i < size; i++) {
            lines.add("x" + random.nextInt(4) + "\n");
        }
        return lines;
    }

    private static int lcs(List<String> a, List<String> b) {
        int[][] table = new int[a.size() + 1][b.size() + 1];
        for (int i = a.size() - 1; i >= 0; i--) {
            for (int j = b.size() - 1; j >= 0; j--) {
                table[i][j] = a.get(i).equals(b.get(j))
                        ? table[i + 1][j + 1] + 1
                        : Math.max(table[i + 1][j], table[i][j + 1]);
            }
        }
        return table[0][0];
    }
}
