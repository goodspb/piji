package com.goodspb.piji.coding.extension;

/**
 * An extension, Pi's extension factory: {@link #register} is called once for each session the extension is
 * added to, and registers the extension's tools, commands and handlers there.
 */
@FunctionalInterface
public interface PijiExtension {

    /**
     * Registers what the extension adds. If this throws, nothing it registered is kept and the error is
     * reported as an {@link ExtensionError}.
     *
     * @param api where to register; usable only during this call
     */
    void register(ExtensionApi api);

    /**
     * Returns the name shown in errors.
     *
     * @return the name; the class name by default
     */
    default String name() {
        return getClass().getName();
    }
}
