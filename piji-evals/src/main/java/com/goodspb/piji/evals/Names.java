package com.goodspb.piji.evals;

import java.util.regex.Pattern;

/** Checks the names that become file names in the results. */
final class Names {

    private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]*");

    private Names() {}

    static void check(String what, String name) {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    what + " must be lowercase letters, digits and hyphens, but is \"" + name + "\"");
        }
    }
}
