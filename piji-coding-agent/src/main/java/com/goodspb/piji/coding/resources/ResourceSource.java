package com.goodspb.piji.coding.resources;

/** Where a resource, such as a skill or a prompt, was found. */
public enum ResourceSource {
    /** The user's directory under {@code ~/.piji}. */
    USER,
    /** The project's directory under {@code .piji} in the working directory. */
    PROJECT,
    /** A path given explicitly, such as on the command line. */
    PATH
}
