package com.goodspb.piji.coding.tools;

import com.goodspb.piji.agent.ToolContext;
import com.goodspb.piji.agent.ToolResult;
import com.goodspb.piji.ai.CancellationToken;
import com.goodspb.piji.ai.TextContent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** A tool context for tests: a working directory, a token and the updates the tool sent. */
record TestContext(Path cwd, CancellationToken cancel, List<ToolResult> updates) implements ToolContext {

    TestContext(Path cwd) {
        this(cwd, CancellationToken.create(), new ArrayList<>());
    }

    @Override
    public void update(ToolResult partial) {
        updates.add(partial);
    }

    static String text(ToolResult result) {
        return ((TextContent) result.content().getFirst()).text();
    }
}
