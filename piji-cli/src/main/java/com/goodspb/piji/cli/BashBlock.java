package com.goodspb.piji.cli;

import com.goodspb.piji.coding.CodingMessage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Renders a shell command the user ran with {@code !} or {@code !!}, after Pi's bash execution component: the
 * command as {@code $ command}, then its output, the last 20 lines unless expanded, then how it ended. A command
 * kept from the model ({@code !!}) is drawn muted instead of in the bash color.
 */
final class BashBlock {

    /** The output lines shown when collapsed, as Pi's preview. */
    static final int PREVIEW = 20;

    /** Shown under the command while it runs. */
    static final String RUNNING = "Running... (Esc to cancel)";

    private final Theme theme;

    BashBlock(Theme theme) {
        this.theme = theme;
    }

    /** The first line: {@code $ command}, bold, in the bash color or muted when excluded from the context. */
    String header(String command, boolean excludeFromContext) {
        String text = theme.bold("$ " + command);
        return excludeFromContext ? theme.muted(text) : theme.bash(text);
    }

    /**
     * Renders a finished command.
     *
     * @param execution the command and how it ended
     * @param expanded whether to show all output
     * @return the lines, the header first
     */
    ToolBlock.Rendered render(CodingMessage.BashExecution execution, boolean expanded) {
        var lines = new ArrayList<String>();
        lines.add(header(execution.command(), execution.excludeFromContext()));
        boolean collapsed = false;
        String output = execution.output().stripTrailing();
        if (!output.isEmpty()) {
            List<String> all = Arrays.asList(output.split("\n", -1));
            int hidden = expanded ? 0 : Math.max(0, all.size() - PREVIEW);
            if (hidden > 0) {
                lines.add(ToolBlock.INDENT + theme.muted("... (" + hidden + " earlier lines, ctrl+o to expand)"));
                collapsed = true;
            }
            all.subList(hidden, all.size()).forEach(line -> lines.add(ToolBlock.INDENT + theme.muted(line)));
        }
        if (execution.cancelled()) {
            lines.add(ToolBlock.INDENT + theme.warning("(cancelled)"));
        } else if (execution.exitCode() != null && execution.exitCode() != 0) {
            lines.add(ToolBlock.INDENT + theme.error("(exit " + execution.exitCode() + ")"));
        }
        if (execution.truncated()) {
            lines.add(ToolBlock.INDENT + theme.warning("[" + execution.truncationNote() + "]"));
        }
        return new ToolBlock.Rendered(List.copyOf(lines), collapsed);
    }
}
