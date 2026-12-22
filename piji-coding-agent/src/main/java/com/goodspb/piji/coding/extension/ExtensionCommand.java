package com.goodspb.piji.coding.extension;

/**
 * A slash command an extension registered.
 *
 * @param name the name, without the slash
 * @param description a line shown in help
 * @param extension the name of the extension that registered it
 */
public record ExtensionCommand(String name, String description, String extension) {}
