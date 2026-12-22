package com.goodspb.piji.cli;

import com.goodspb.piji.coding.extension.ExtensionError;
import java.io.PrintStream;
import java.util.function.Consumer;

/**
 * Where extensions' notifications and errors go. Sessions are created before the mode that shows them is ready,
 * so they write here and the mode redirects this to its own output: the editor in interactive mode, events in RPC
 * mode. Until then, and in print mode, both go to stderr.
 */
final class ExtensionOutput {

    private volatile Consumer<String> notifications;
    private volatile Consumer<ExtensionError> errors;

    /**
     * Creates an output that writes to stderr.
     *
     * @param err the error stream
     */
    ExtensionOutput(PrintStream err) {
        this.notifications = err::println;
        this.errors = error -> err.println(error.message());
    }

    /**
     * Sends later notifications and errors elsewhere.
     *
     * @param notifications receives each notification
     * @param errors receives each error
     */
    void redirect(Consumer<String> notifications, Consumer<ExtensionError> errors) {
        this.notifications = notifications;
        this.errors = errors;
    }

    /**
     * Shows a notification.
     *
     * @param message the text
     */
    void notify(String message) {
        notifications.accept(message);
    }

    /**
     * Shows an error.
     *
     * @param error the failure
     */
    void error(ExtensionError error) {
        errors.accept(error);
    }
}
