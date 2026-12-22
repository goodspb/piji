package com.goodspb.piji.coding.extension;

/** Decides whether a tool call runs. */
@FunctionalInterface
public interface ToolCallHandler {

    /**
     * Decides about a call.
     *
     * @param event the call
     * @param ctx the session
     * @return whether it runs
     */
    ToolCallDecision onToolCall(ToolCallEvent event, ExtensionContext ctx);
}
