package com.goodspb.piji.coding.extension;

import java.util.Objects;

/** Whether a tool call runs. */
public sealed interface ToolCallDecision {

    /**
     * Lets the call run.
     *
     * @return the decision
     */
    static ToolCallDecision allow() {
        return Allow.INSTANCE;
    }

    /**
     * Stops the call; the model gets the reason as an error result.
     *
     * @param reason why
     * @return the decision
     */
    static ToolCallDecision block(String reason) {
        return new Block(reason);
    }

    /** The call runs. */
    record Allow() implements ToolCallDecision {
        static final Allow INSTANCE = new Allow();
    }

    /**
     * The call is stopped.
     *
     * @param reason why, shown to the model
     */
    record Block(String reason) implements ToolCallDecision {

        /** Checks the reason. */
        public Block {
            Objects.requireNonNull(reason, "reason");
        }
    }
}
