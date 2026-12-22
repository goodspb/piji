package com.goodspb.piji.coding.extension;

import com.goodspb.piji.agent.AfterToolCall;
import org.jspecify.annotations.Nullable;

/** Inspects a tool result before the model sees it. */
@FunctionalInterface
public interface ToolResultHandler {

    /**
     * Inspects a result.
     *
     * @param event the call and its result
     * @param ctx the session
     * @return the parts to replace, or {@code null} to keep the result
     */
    AfterToolCall.@Nullable Replacement onToolResult(ToolResultEvent event, ExtensionContext ctx);
}
