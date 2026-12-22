package com.goodspb.piji.coding.extension;

/** Runs a slash command. */
@FunctionalInterface
public interface CommandHandler {

    /**
     * Runs the command.
     *
     * @param args the text after the command name, trimmed; empty when there is none
     * @param ctx the session
     * @throws Exception if the command fails; reported as an {@link ExtensionError}
     */
    void run(String args, ExtensionContext ctx) throws Exception;
}
