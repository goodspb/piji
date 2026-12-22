package com.goodspb.piji.coding.extension;

/**
 * An extension that failed, Pi's {@code extension_error}: the session reports it and goes on.
 *
 * @param extension the extension's {@link PijiExtension#name}
 * @param where what failed, such as {@code register}, {@code tool_call}, {@code event TurnEnd} or
 *     {@code command /name}
 * @param error what went wrong
 */
public record ExtensionError(String extension, String where, Throwable error) {

    /**
     * Returns a one-line description.
     *
     * @return the extension, where and the error's message
     */
    public String message() {
        String detail = error.getMessage() == null ? error.toString() : error.getMessage();
        return "Extension " + extension + " failed in " + where + ": " + detail;
    }
}
