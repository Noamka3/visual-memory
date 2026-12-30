package dev.visualmemory.aiservice.infrastructure;

import java.util.Arrays;

/**
 * Recognizes bytes that begin and end like a JPEG file. This notices another kind of file and one that
 * was cut off. It does not show that the picture is valid or safe to decode: nothing between the two
 * ends is looked at, and the backend has no decoder on purpose.
 */
final class JpegSignature {

    /** Start of image, and the first byte of the block that has to follow. */
    private static final byte[] START = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    /** End of image. */
    private static final byte[] END = {(byte) 0xFF, (byte) 0xD9};

    private JpegSignature() {
    }

    static boolean matches(byte[] content) {
        if (content.length < START.length + END.length) {
            return false;
        }
        int endOffset = content.length - END.length;
        return Arrays.equals(content, 0, START.length, START, 0, START.length)
                && Arrays.equals(content, endOffset, content.length, END, 0, END.length);
    }
}
