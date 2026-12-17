package com.goodspb.piji.ai.schema;

/**
 * One way a value fails its schema.
 *
 * @param path where, as a JSON Pointer such as {@code /edits/0/oldText}; empty for the value itself
 * @param message what is wrong, such as {@code expected string, got number}
 */
public record ValidationError(String path, String message) {

    /**
     * Returns the error as {@code path: message}, with {@code /} for the value itself.
     *
     * @return the error text
     */
    @Override
    public String toString() {
        return (path.isEmpty() ? "/" : path) + ": " + message;
    }
}
