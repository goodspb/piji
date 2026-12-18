package com.goodspb.piji.agent;

/**
 * A transcript entry of the application, such as a notice in a UI. The model does not see it unless
 * {@link AgentOptions#convertToLlm()} turns it into a model message. Higher modules define their own sealed
 * hierarchies under this interface.
 */
public non-sealed interface AppMessage extends AgentMessage {

    /**
     * Returns the kind of message, for serialization and display.
     *
     * @return a short name such as {@code bash_execution}
     */
    String kind();
}
