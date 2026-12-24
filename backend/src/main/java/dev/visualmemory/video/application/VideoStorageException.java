package dev.visualmemory.video.application;

/**
 * A video file could not be stored, read or deleted.
 *
 * <p>Messages name at most the storage key, never an absolute path. The cause (often an
 * {@link java.io.IOException}) may contain a path: it never reaches a client, and logs name only
 * its class, never its message.
 */
public class VideoStorageException extends RuntimeException {

    public VideoStorageException(String message) {
        super(message);
    }

    public VideoStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
