package com.goodspb.piji.ai.internal;

/** String helpers shared by the providers. */
public final class Text {

    private Text() {}

    /**
     * Removes unpaired UTF-16 surrogates, which are not valid Unicode and make APIs reject the request.
     * Pairs are kept; a lone high or low surrogate is dropped.
     *
     * @param text the text to clean
     * @return the text without unpaired surrogates; the same instance when there were none
     */
    public static String sanitizeSurrogates(String text) {
        StringBuilder out = null;
        int length = text.length();
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            boolean paired = Character.isHighSurrogate(c)
                    && i + 1 < length
                    && Character.isLowSurrogate(text.charAt(i + 1));
            if (paired) {
                if (out != null) {
                    out.append(c).append(text.charAt(i + 1));
                }
                i++;
            } else if (Character.isSurrogate(c)) {
                if (out == null) {
                    out = new StringBuilder(length).append(text, 0, i);
                }
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? text : out.toString();
    }

    /**
     * Returns a short deterministic hash of a string, for shortening ids that are too long. The result matches
     * pi's {@code shortHash}, so ids derived from the same input agree across both.
     *
     * @param text the string to hash
     * @return the hash in base 36, at most 14 characters
     */
    public static String shortHash(String text) {
        int h1 = 0xdeadbeef;
        int h2 = 0x41c6ce57;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            h1 = (h1 ^ c) * (int) 2654435761L;
            h2 = (h2 ^ c) * 1597334677;
        }
        h1 = ((h1 ^ (h1 >>> 16)) * (int) 2246822507L) ^ ((h2 ^ (h2 >>> 13)) * (int) 3266489909L);
        h2 = ((h2 ^ (h2 >>> 16)) * (int) 2246822507L) ^ ((h1 ^ (h1 >>> 13)) * (int) 3266489909L);
        return Integer.toUnsignedString(h2, 36) + Integer.toUnsignedString(h1, 36);
    }
}
