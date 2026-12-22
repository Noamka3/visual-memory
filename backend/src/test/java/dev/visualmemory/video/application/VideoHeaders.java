package dev.visualmemory.video.application;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.ByteArrayOutputStream;
import java.util.HexFormat;

/**
 * Container headers for tests. The {@code REAL_*} values are the first bytes of files written by
 * ffmpeg (testsrc, 64x64, 1 s); no video files are kept in the repository.
 */
final class VideoHeaders {

    /** {@code ffmpeg ... -c:v libx264 a.mp4}: ftyp isom, minor 0x200, compatible isom iso2 avc1 mp41. */
    static final byte[] REAL_MP4 = hex("00000020" + "66747970" + "69736f6d" + "00000200" + "69736f6d69736f32617663316d703431");

    /** {@code ffmpeg ... -c:v libvpx-vp9 a.webm}: the 36-byte EBML header, DocType "webm". */
    static final byte[] REAL_WEBM = hex("1a45dfa3" + "9f"
            + "42868101" + "42f78101" + "42f28104" + "42f38108" + "428284" + "7765626d" + "42878102" + "42858102");

    /** {@code ffmpeg ... -c:v libx264 a.mkv}: the 40-byte EBML header, DocType "matroska". */
    static final byte[] REAL_MKV = hex("1a45dfa3" + "a3"
            + "42868101" + "42f78101" + "42f28104" + "42f38108" + "428288" + "6d6174726f736b61" + "42878104" + "42858102");

    /** {@code ffmpeg ... a.mov}: ftyp "qt  " (QuickTime). */
    static final byte[] REAL_MOV = hex("00000014" + "66747970" + "71742020" + "00000200" + "71742020");

    /** {@code ffmpeg ... -c:a aac a.m4a}: ftyp "M4A ", compatible M4A isom iso2 (audio only). */
    static final byte[] REAL_M4A = hex("0000001c" + "66747970" + "4d344120" + "00000200" + "4d34412069736f6d69736f32");

    static final long EBML_HEADER_ID = 0x1A45DFA3L;
    static final long DOC_TYPE_ID = 0x4282L;
    static final long EBML_VERSION_ID = 0x4286L;
    static final long VOID_ID = 0xECL;
    static final long CRC32_ID = 0xBFL;

    private VideoHeaders() {
    }

    /** An ftyp box with the given size field (written as 4 unsigned bytes) and brands. */
    static byte[] ftyp(long sizeField, String majorBrand, String... compatibleBrands) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int shift = 24; shift >= 0; shift -= 8) {
            out.write((int) (sizeField >>> shift) & 0xFF);
        }
        out.writeBytes("ftyp".getBytes(US_ASCII));
        out.writeBytes(majorBrand.getBytes(US_ASCII));
        out.writeBytes(new byte[] {0, 0, 2, 0});
        for (String brand : compatibleBrands) {
            out.writeBytes(brand.getBytes(US_ASCII));
        }
        return out.toByteArray();
    }

    /** An ftyp box whose size field is its real length. */
    static byte[] ftyp(String majorBrand, String... compatibleBrands) {
        return ftyp(16 + 4L * compatibleBrands.length, majorBrand, compatibleBrands);
    }

    /** An EBML element: its ID bytes, a 1-byte size (up to 126), then the data. */
    static byte[] element(long id, byte[] data) {
        if (data.length > 126) {
            throw new IllegalArgumentException("use elementWithSize for longer data");
        }
        return concat(idBytes(id), new byte[] {(byte) (0x80 | data.length)}, data);
    }

    /** An EBML element with an explicit, already encoded size field. */
    static byte[] elementWithSize(long id, byte[] encodedSize, byte[] data) {
        return concat(idBytes(id), encodedSize, data);
    }

    static byte[] docType(String value) {
        return element(DOC_TYPE_ID, value.getBytes(US_ASCII));
    }

    static byte[] ebmlHeader(byte[]... children) {
        return element(EBML_HEADER_ID, concat(children));
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    static byte[] hex(String value) {
        return HexFormat.of().parseHex(value);
    }

    private static byte[] idBytes(long id) {
        int width = (Long.SIZE - Long.numberOfLeadingZeros(id) + 7) / 8;
        byte[] bytes = new byte[width];
        for (int i = 0; i < width; i++) {
            bytes[i] = (byte) (id >>> (8 * (width - 1 - i)));
        }
        return bytes;
    }
}
