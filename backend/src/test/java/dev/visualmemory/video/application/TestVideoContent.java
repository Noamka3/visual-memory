package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.VideoHeaders.REAL_MP4;
import static dev.visualmemory.video.application.VideoHeaders.REAL_WEBM;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Random;

/**
 * Upload content and input streams shared by the upload tests. The two content methods are
 * public, so that the HTTP tests of {@code video.api} upload bytes from the same definition.
 */
public final class TestVideoContent {

    private TestVideoContent() {
    }

    /** A valid MP4 start followed by deterministic pseudo-random bytes, {@code length} in total. */
    public static byte[] mp4(int length) {
        return padded(REAL_MP4, length);
    }

    /** The same with a valid WebM start. */
    public static byte[] webm(int length) {
        return padded(REAL_WEBM, length);
    }

    private static byte[] padded(byte[] header, int length) {
        byte[] bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        System.arraycopy(header, 0, bytes, 0, Math.min(header.length, length));
        return bytes;
    }

    static InputStream stream(byte[] bytes) {
        return new ByteArrayInputStream(bytes);
    }

    /** Returns at most {@code maxPerRead} bytes per call, like a slow network stream. */
    static final class TricklingStream extends InputStream {

        private final ByteArrayInputStream source;
        private final int maxPerRead;

        TricklingStream(byte[] bytes, int maxPerRead) {
            this.source = new ByteArrayInputStream(bytes);
            this.maxPerRead = maxPerRead;
        }

        @Override
        public int read() {
            return source.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int count) {
            return source.read(buffer, offset, Math.min(count, maxPerRead));
        }
    }

    /** Counts the bytes read and records whether it was closed. */
    static final class TrackingStream extends ByteArrayInputStream {

        long bytesRead;
        boolean closed;

        TrackingStream(byte[] bytes) {
            super(bytes);
        }

        @Override
        public synchronized int read() {
            int value = super.read();
            if (value >= 0) {
                bytesRead++;
            }
            return value;
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int count) {
            int read = super.read(buffer, offset, count);
            if (read > 0) {
                bytesRead += read;
            }
            return read;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
