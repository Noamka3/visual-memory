package dev.visualmemory.video.application;

import dev.visualmemory.video.application.UploadRefusedException.Reason;
import java.util.Objects;

/**
 * Decides whether one more upload may begin, before anything of it is received (ARCHITECTURE §10.6).
 *
 * <p>Two things are limited: how many uploads run at once, because each keeps one of the server's threads
 * until it has arrived; and the disk space that they may take, because PostgreSQL on the same disk stops
 * when the disk is full.
 *
 * <p>Both are checked and taken in one step, so two uploads cannot both get the last place or the last space.
 */
public class UploadCapacity {

    /** The temporary file of the request, and the stored video. Both exist for a moment. */
    private static final int COPIES_OF_AN_UPLOAD = 2;

    private final int maxConcurrentUploads;
    private final long bytesToKeepFree;
    private final FreeDiskSpace disk;

    private int runningUploads;
    private long reservedBytes;

    public UploadCapacity(int maxConcurrentUploads, long bytesToKeepFree, FreeDiskSpace disk) {
        if (maxConcurrentUploads < 1) {
            throw new IllegalArgumentException("at least one upload must be allowed");
        }
        if (bytesToKeepFree < 0) {
            throw new IllegalArgumentException("the space to keep free must not be negative");
        }
        this.maxConcurrentUploads = maxConcurrentUploads;
        this.bytesToKeepFree = bytesToKeepFree;
        this.disk = Objects.requireNonNull(disk, "disk is required");
    }

    /**
     * Takes a place and disk space for one upload. The caller must close the place, however the upload ends.
     *
     * @param requestBytes the size of the whole request, which the server enforces while it arrives
     * @throws UploadRefusedException if there is no place or not enough space; nothing is taken then
     */
    public synchronized Place enter(long requestBytes) {
        if (requestBytes < 0) {
            throw new IllegalArgumentException("the size of the request must not be negative");
        }
        if (runningUploads >= maxConcurrentUploads) {
            throw new UploadRefusedException(Reason.TOO_MANY_UPLOADS);
        }
        // What a running upload has written already is counted twice: it is reserved, and no longer free.
        // That refuses a little too early, and never too late.
        long available = disk.bytes() - reservedBytes - bytesToKeepFree;
        if (requestBytes > available / COPIES_OF_AN_UPLOAD) {
            throw new UploadRefusedException(Reason.NOT_ENOUGH_DISK_SPACE);
        }
        long bytes = requestBytes * COPIES_OF_AN_UPLOAD;
        runningUploads++;
        reservedBytes += bytes;
        return new Place(bytes);
    }

    private synchronized void leave(long bytes) {
        runningUploads--;
        reservedBytes -= bytes;
    }

    /** What one upload has taken, until {@link #close}. Closing it again has no effect. */
    public final class Place implements AutoCloseable {

        private final long bytes;
        private boolean isClosed;

        private Place(long bytes) {
            this.bytes = bytes;
        }

        @Override
        public void close() {
            if (!isClosed) {
                isClosed = true;
                leave(bytes);
            }
        }
    }
}
