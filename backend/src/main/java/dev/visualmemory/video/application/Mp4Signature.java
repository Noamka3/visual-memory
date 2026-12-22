package dev.visualmemory.video.application;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.util.Set;

/**
 * Recognizes the start of an MP4 file: an ISO base media {@code ftyp} box with an accepted video
 * major brand.
 *
 * <p>Box layout: size (4 bytes, unsigned big-endian, including the header), type {@code ftyp},
 * major brand (4 bytes), minor version (4 bytes), then compatible brands (4 bytes each). The whole
 * box must be inside the prefix; nothing after it is read.
 *
 * <p>MVP policy: only the major brand counts, and only the brands below. Compatible brands are
 * ignored, because an audio-only M4A file lists {@code isom} among them. Valid files with other
 * major brands are rejected on purpose.
 */
final class Mp4Signature {

    /** ISO base media versions, MP4 v1/v2, AVC and DASH (meanings checked at mp4ra.org). */
    static final Set<String> VIDEO_MAJOR_BRANDS =
            Set.of("isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1", "dash");

    private static final String FTYP = "ftyp";
    private static final int BRAND_BYTES = 4;
    private static final int TYPE_OFFSET = 4;
    private static final int MAJOR_BRAND_OFFSET = 8;
    private static final int MIN_BOX_BYTES = 16; // size, type, major brand, minor version

    private Mp4Signature() {
    }

    static boolean matches(byte[] prefix) {
        if (prefix.length < MIN_BOX_BYTES) {
            return false;
        }
        long boxSize = unsignedInt(prefix, 0);
        boolean validSize = boxSize >= MIN_BOX_BYTES
                && boxSize <= prefix.length
                && (boxSize - MIN_BOX_BYTES) % BRAND_BYTES == 0;
        return validSize
                && FTYP.equals(ascii(prefix, TYPE_OFFSET))
                && VIDEO_MAJOR_BRANDS.contains(ascii(prefix, MAJOR_BRAND_OFFSET));
    }

    private static long unsignedInt(byte[] bytes, int offset) {
        long value = 0;
        for (int i = 0; i < Integer.BYTES; i++) {
            value = (value << Byte.SIZE) | (bytes[offset + i] & 0xFF);
        }
        return value;
    }

    private static String ascii(byte[] bytes, int offset) {
        return new String(bytes, offset, BRAND_BYTES, US_ASCII);
    }
}
