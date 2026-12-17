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
}
