package dev.visualmemory.video.application;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.util.Arrays;

/**
 * Recognizes the start of a WebM file: an EBML header (RFC 8794) whose DocType is {@code webm}.
 *
 * <p>WebM is a subset of Matroska and uses the same EBML container; the DocType ({@code webm}
 * versus {@code matroska}) is the only difference visible in the header. A Matroska file renamed
 * to {@code .webm} is therefore rejected, but a {@code webm} DocType says nothing about the codecs.
 *
 * <p>Only the EBML header is parsed, and it must lie entirely inside the prefix:
 * <ul>
 *   <li>Element IDs are 1 to 4 bytes and data sizes 1 to 8 bytes (the header defaults).</li>
 *   <li>An unknown size, an element that ends outside its parent, or an invalid length marker
 *       rejects the file.</li>
 *   <li>Exactly one DocType is required. Trailing 0x00 bytes are allowed (RFC 8794, section 13);
 *       the rest must equal {@code webm} exactly.</li>
 *   <li>Other children (versions, CRC-32, Void) are skipped.</li>
 * </ul>
 */
final class WebmSignature {

    private static final long EBML_HEADER_ID = 0x1A45DFA3L;
    private static final long DOC_TYPE_ID = 0x4282L;
    private static final byte[] WEBM = "webm".getBytes(US_ASCII);
    private static final int MAX_ID_BYTES = 4;
    private static final int MAX_SIZE_BYTES = 8;

    private WebmSignature() {
    }

    static boolean matches(byte[] prefix) {
        try {
            return isWebmHeader(new Cursor(prefix));
        } catch (MalformedHeader ex) {
            return false;
        }
    }

    private static boolean isWebmHeader(Cursor cursor) throws MalformedHeader {
        int prefixEnd = cursor.length();
        if (cursor.readId(prefixEnd) != EBML_HEADER_ID) {
            return false;
        }
        int headerEnd = cursor.endOfElement(cursor.readSize(prefixEnd), prefixEnd);
        byte[] docType = null;
        while (cursor.position() < headerEnd) {
            long id = cursor.readId(headerEnd);
            int elementEnd = cursor.endOfElement(cursor.readSize(headerEnd), headerEnd);
            if (id == DOC_TYPE_ID) {
                if (docType != null) {
                    throw new MalformedHeader();
                }
                docType = cursor.bytesUntil(elementEnd);
            }
            cursor.moveTo(elementEnd);
        }
        return docType != null && Arrays.equals(withoutTrailingNulls(docType), WEBM);
    }

    private static byte[] withoutTrailingNulls(byte[] value) {
        int end = value.length;
        while (end > 0 && value[end - 1] == 0) {
            end--;
        }
        return Arrays.copyOf(value, end);
    }

    /** Reads EBML variable-size integers within explicit bounds; never reads past the prefix. */
    private static final class Cursor {

        private static final long UNKNOWN_SIZE = -1;

        private final byte[] bytes;
        private int position;

        Cursor(byte[] bytes) {
            this.bytes = bytes;
        }

        int length() {
            return bytes.length;
        }

        int position() {
            return position;
        }

        void moveTo(int newPosition) {
            position = newPosition;
        }

        /** An element ID keeps its length marker, as IDs are written in RFC 8794. */
        long readId(int limit) throws MalformedHeader {
            int width = width(limit, MAX_ID_BYTES);
            long value = 0;
            for (int i = 0; i < width; i++) {
                value = (value << Byte.SIZE) | (bytes[position++] & 0xFF);
            }
            return value;
        }

        /** A data size without its length marker; all data bits set means "unknown size". */
        long readSize(int limit) throws MalformedHeader {
            int width = width(limit, MAX_SIZE_BYTES);
            long value = bytes[position++] & (0xFF >>> width);
            for (int i = 1; i < width; i++) {
                value = (value << Byte.SIZE) | (bytes[position++] & 0xFF);
            }
            long allDataBitsSet = (1L << (7 * width)) - 1;
            return value == allDataBitsSet ? UNKNOWN_SIZE : value;
        }

        /** The end offset of an element whose data starts here; it must lie within {@code limit}. */
        int endOfElement(long size, int limit) throws MalformedHeader {
            if (size == UNKNOWN_SIZE || size > limit - position) {
                throw new MalformedHeader();
            }
            return position + (int) size;
        }

        byte[] bytesUntil(int end) {
            return Arrays.copyOfRange(bytes, position, end);
        }

        /** The number of leading zero bits plus one gives the length of a variable-size integer. */
        private int width(int limit, int maxWidth) throws MalformedHeader {
            if (position >= limit) {
                throw new MalformedHeader();
            }
            int first = bytes[position] & 0xFF;
            int width = Integer.numberOfLeadingZeros(first) - (Integer.SIZE - Byte.SIZE) + 1;
            if (first == 0 || width > maxWidth || width > limit - position) {
                throw new MalformedHeader();
            }
            return width;
        }
    }

    /** Signals a malformed header inside the parser; never leaves this class. */
    private static final class MalformedHeader extends Exception {

        MalformedHeader() {
            // No message, cause, suppression or stack trace: it only steers control flow, and it
            // stays cheap on a path that parses untrusted uploads.
            super(null, null, false, false);
        }
    }
}
