package com.goodspb.piji.coding;

import com.goodspb.piji.coding.tools.EditTool;
import com.goodspb.piji.coding.tools.ReadTool;
import com.goodspb.piji.coding.tools.WriteTool;
import java.util.List;

/** The built-in tool sets. Tools resolve relative paths against {@code ToolContext.cwd()}. */
public final class CodingTools {

    private CodingTools() {}

    /**
     * Returns the tools enabled by default.
     *
     * @return the default tools, in prompt order
     */
    public static List<CodingTool> defaults() {
        return List.of(new ReadTool(), new WriteTool(), new EditTool());
    }
}
