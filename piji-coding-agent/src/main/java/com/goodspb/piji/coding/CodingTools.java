package com.goodspb.piji.coding;

import com.goodspb.piji.coding.tools.BashTool;
import com.goodspb.piji.coding.tools.EditTool;
import com.goodspb.piji.coding.tools.ReadTool;
import com.goodspb.piji.coding.tools.WriteTool;
import java.nio.file.Path;
import java.util.List;

/** The built-in tool sets. Tools resolve relative paths against {@code ToolContext.cwd()}. */
public final class CodingTools {

    private CodingTools() {}

    /**
     * Returns the tools enabled by default.
     *
     * @return read, bash, edit and write, in Pi's order
     */
    public static List<CodingTool> defaults() {
        return defaults(BashTool.DEFAULT_SHELL);
    }

    /**
     * Returns the tools enabled by default, with bash run by another bash-compatible shell.
     *
     * @param shell the shell the bash tool runs, as {@code shell -c command}
     * @return read, bash, edit and write, in Pi's order
     */
    public static List<CodingTool> defaults(Path shell) {
        return List.of(new ReadTool(), new BashTool(shell), new EditTool(), new WriteTool());
    }
}
