package dev.visualmemory.video.api;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.core.io.Resource;

/**
 * Exactly {@code length} bytes of a stored file, starting at {@code start}: the body of a content
 * response, whose length was already promised in {@code Content-Length}.
 *
 * <p>The file was checked before the response started, but it can change afterwards. This stream
 * never yields more than the promised bytes, and fails instead of ending quietly when the file
 * turns out to be shorter or to be gone.
 *
 * <p>Every failure to read the file is a {@link StoredFileReadException}, whatever the storage
 * threw. The frameworks around this stream read meaning into exception types and messages:
 * Spring's resource converter swallows a {@link FileNotFoundException} and completes the response
 * with an empty body, and {@code DisconnectedClientHelper} takes any {@code EOFException}, and
 * any message that mentions a broken pipe, for a client that went away.
 */
final class StoredBytes extends FilterInputStream {

    private long remaining;

    private StoredBytes(InputStream file, long length) {
        super(file);
        this.remaining = length;
    }

    static InputStream of(Resource file, long start, long length) throws StoredFileReadException {
        InputStream in;
        try {
            in = file.getInputStream();
        } catch (IOException ex) {
            throw new StoredFileReadException(ex);
        }
        try {
            in.skipNBytes(start);
        } catch (IOException ex) {
            StoredFileReadException failure = ex instanceof EOFException ? endedEarly() : new StoredFileReadException(ex);
            closeAfter(failure, in);
            throw failure;
        }
        return new StoredBytes(in, length);
    }

    private static void closeAfter(StoredFileReadException failure, InputStream in) {
        try {
            in.close();
        } catch (IOException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    private static StoredFileReadException endedEarly() {
        return new StoredFileReadException("the stored file ended before the promised length");
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (remaining == 0) {
            return -1; // every promised byte has been read
        }
        if (length == 0) {
            return 0; // InputStream contract for a zero-length read
        }
        int read;
        try {
            read = in.read(buffer, offset, (int) Math.min(length, remaining));
        } catch (IOException ex) {
            throw new StoredFileReadException(ex);
        }
        if (read < 0) {
            throw endedEarly();
        }
        remaining -= read;
        return read;
    }

    @Override
    public long skip(long count) throws IOException {
        if (count <= 0) {
            return 0; // a file's own stream would move backwards for a negative count
        }
        long skipped;
        try {
            skipped = in.skip(Math.min(count, remaining));
        } catch (IOException ex) {
            throw new StoredFileReadException(ex);
        }
        remaining -= skipped;
        return skipped;
    }

    @Override
    public int available() throws IOException {
        try {
            return (int) Math.min(in.available(), remaining);
        } catch (IOException ex) {
            throw new StoredFileReadException(ex);
        }
    }

    @Override
    public boolean markSupported() {
        return false;
    }
}
