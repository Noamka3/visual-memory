package dev.visualmemory.video.infrastructure;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Reserves the storage directory for this backend, from the start until it ends (ARCHITECTURE §10.5).
 *
 * <p>Removing temporary files at the start is safe only if no other backend is receiving an upload
 * into them. So whatever changes files in the directory needs this lock first; a second backend
 * does not start, whichever port it uses.
 *
 * <p>The operating system holds the lock and releases it when the process ends, also after a crash or
 * {@code SIGKILL}. The file itself stays; that it exists does not mean that the directory is in use.
 * Nobody may delete it while a backend runs: a second backend could then lock a new one.
 *
 * <p><b>The file must not be opened anywhere else in this process.</b> On macOS and Linux, closing it
 * there would release the lock without a word (see {@link java.nio.channels.FileLock}).
 *
 * <p>Limit: it works between processes of one computer, not between computers that share a disk.
 */
public final class VideoStorageLock implements AutoCloseable {

    private static final String LOCK_FILE = ".lock";
    private static final String SETTING = VideoStorageProperties.SETTING;

    private final Path root;
    /** Kept open on purpose: closing it releases the lock. */
    private final FileChannel lockedFile;

    private VideoStorageLock(Path root, FileChannel lockedFile) {
        this.root = root;
        this.lockedFile = lockedFile;
    }

    /** Creates the directory if it is missing; fails with an {@link IllegalStateException} if it is in use. */
    public static VideoStorageLock take(Path configuredRoot) {
        Objects.requireNonNull(configuredRoot, "storage root is required");
        Path root = StorageDirectories.prepareRoot(configuredRoot);
        return new VideoStorageLock(root, openAndLock(root.resolve(LOCK_FILE)));
    }

    /** The real path of the storage directory. */
    public Path root() {
        return root;
    }

    @Override
    public void close() {
        closeQuietly(lockedFile);
    }

    private static FileChannel openAndLock(Path file) {
        FileChannel channel = null;
        boolean isLocked = false;
        try {
            channel = FileChannel.open(file, CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
            isLocked = channel.tryLock() != null;
        } catch (OverlappingFileLockException ex) {
            // Held by this same process, which happens only in tests: a backend takes the lock once.
            // Closing the channel below also takes the first lock away, as the class comment warns.
        } catch (IOException | UnsupportedOperationException ex) {
            throw new IllegalStateException(SETTING + " must be a writable directory that supports file locks.", ex);
        } finally {
            if (!isLocked) {
                closeQuietly(channel);
            }
        }
        if (!isLocked) {
            throw new IllegalStateException(SETTING + " is already used by another running backend.");
        }
        return channel;
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (IOException ex) {
            // Nothing was written to the file, and the end of the process releases the lock anyway.
        }
    }
}
