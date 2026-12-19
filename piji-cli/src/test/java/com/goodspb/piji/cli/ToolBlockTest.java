package com.goodspb.piji.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.goodspb.piji.agent.ToolResult;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class ToolBlockTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ToolBlock plain = new ToolBlock(Theme.PLAIN);

    private static String numbered(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> "line " + i).collect(Collectors.joining("\n"));
    }

    private static ObjectNode args(String... pairs) {
        ObjectNode node = JSON.createObjectNode();
        for (int i = 0; i < pairs.length; i += 2) {
            node.put(pairs[i], pairs[i + 1]);
        }
        return node;
    }

    @Test
    void bashShowsItsLastFiveLinesUntilExpanded() {
        var call = new ToolBlock.Call("bash", args("command", "seq 7"), ToolResult.text(numbered(7) + "\n"), false);

        ToolBlock.Rendered collapsed = plain.render(call, false);
        ToolBlock.Rendered expanded = plain.render(call, true);

        assertThat(collapsed.lines()).containsExactly("● bash  seq 7", "  ... (2 earlier lines, ctrl+o to expand)",
                "  line 3", "  line 4", "  line 5", "  line 6", "  line 7");
        assertThat(collapsed.collapsed()).isTrue();
        assertThat(expanded.lines()).hasSize(8).endsWith("  line 7");
        assertThat(expanded.collapsed()).isFalse();
    }

    @Test
    void bashMovesTheSavedOutputFooterIntoAWarning() {
        ObjectNode details = JSON.createObjectNode().put("fullOutputPath", "/tmp/out.log");
        details.putObject("truncation").put("truncatedBy", "lines").put("totalLines", 900).put("outputLines", 2);
        var result = ToolResult.text("a\nb\n\n[Showing lines 899-900 of 900. Full output: /tmp/out.log]")
                .withDetails(details);

        assertThat(plain.render(new ToolBlock.Call("bash", args("command", "big"), result, false), false).lines())
                .containsExactly("● bash  big", "  a", "  b",
                        "  [Full output: /tmp/out.log. Truncated: showing 2 of 900 lines]");
    }

    @Test
    void readShowsNothingUntilExpandedAndItsRangeInTheTitle() {
        ObjectNode readArgs = args("path", "a.txt").put("offset", 5).put("limit", 10);
        var call = new ToolBlock.Call("read", readArgs, ToolResult.text("x\ny\n"), false);

        assertThat(plain.render(call, false)).isEqualTo(
                new ToolBlock.Rendered(java.util.List.of("● read  a.txt:5-14"), true));
        assertThat(plain.render(call, true).lines()).containsExactly("● read  a.txt:5-14", "  x", "  y");
    }

    @Test
    void writeShowsTheFirstTenLinesItWrote() {
        var call = new ToolBlock.Call("write", args("path", "n.txt", "content", numbered(12)),
                ToolResult.text("Successfully wrote"), false);

        assertThat(plain.render(call, false).lines()).hasSize(12).startsWith("● write  n.txt", "  line 1")
                .endsWith("  line 10", "  ... (2 more lines, ctrl+o to expand)");
    }

    @Test
    void editColorsItsWholeDiff() {
        var result = ToolResult.text("Successfully replaced 1 block(s) in a.txt.")
                .withDetails(JSON.createObjectNode().put("diff", " 1 keep\n-2 old\n+2 new\n   ..."));

        assertThat(new ToolBlock(Theme.ANSI).render(new ToolBlock.Call("edit", args("path", "a.txt"), result, false),
                false).lines()).containsExactly("\u001b[1m● edit\u001b[22m  a.txt", "  \u001b[38;5;145m 1 keep\u001b[39m",
                "  \u001b[38;5;174m-2 old\u001b[39m", "  \u001b[38;5;72m+2 new\u001b[39m", "  \u001b[38;5;145m   ...\u001b[39m");
    }

    @Test
    void failuresAndOtherToolsShowTheirFirstLines() {
        var failed = new ToolBlock.Call("edit", args("path", "a.txt"), ToolResult.error("No match in a.txt"), true);
        var custom = new ToolBlock.Call("lookup", args("q", "x\ny"), ToolResult.text("found"), false);

        assertThat(plain.render(failed, false).lines()).containsExactly("● edit  a.txt", "  No match in a.txt");
        assertThat(plain.render(custom, false).lines()).containsExactly("● lookup  x …", "  found");
    }
}
