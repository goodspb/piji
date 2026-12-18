package com.goodspb.piji.coding.internal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/** Looks at the first bytes of a file to tell images and binary files from text. */
public final class FileSniffer {

    private static final int SNIFF_BYTES = 8 * 1024;
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};

    private FileSniffer() {}

    /**
     * What the first bytes of a file say.
     *
     * @param imageMimeType the MIME type of a supported image, or {@code null}
     * @param binary whether the file looks binary: it holds a NUL byte
     */
    public record Kind(@Nullable String imageMimeType, boolean binary) {}

    /**
     * Sniffs a file.
     *
     * @param file the file
     * @return what it looks like
     * @throws IOException if it cannot be read
     */
    public static Kind sniff(Path file) throws IOException {
        byte[] head;
        try (InputStream in = Files.newInputStream(file)) {
            head = in.readNBytes(SNIFF_BYTES);
        }
        String image = imageMimeType(head);
        boolean binary = image == null && contains(head, (byte) 0);
        return new Kind(image, binary);
    }

    /** PNG, JPEG, GIF and WebP, detected as Pi's {@code detectSupportedImageMimeType}. */
    static @Nullable String imageMimeType(byte[] head) {
        if (startsWith(head, 0, new byte[] {(byte) 0xff, (byte) 0xd8, (byte) 0xff})) {
            return head.length > 3 && head[3] == (byte) 0xf7 ? null : "image/jpeg";
        }
        if (startsWith(head, 0, PNG)) {
            return "image/png";
        }
        if (startsWithAscii(head, 0, "GIF87a") || startsWithAscii(head, 0, "GIF89a")) {
            return "image/gif";
        }
        if (startsWithAscii(head, 0, "RIFF") && startsWithAscii(head, 8, "WEBP")) {
            return "image/webp";
        }
        return null;
    }

    private static boolean startsWithAscii(byte[] data, int offset, String text) {
        return startsWith(data, offset, text.getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean startsWith(byte[] data, int offset, byte[] prefix) {
        return data.length >= offset + prefix.length
                && Arrays.equals(data, offset, offset + prefix.length, prefix, 0, prefix.length);
    }

    private static boolean contains(byte[] data, byte value) {
        for (byte b : data) {
            if (b == value) {
                return true;
            }
        }
        return false;
    }
}
