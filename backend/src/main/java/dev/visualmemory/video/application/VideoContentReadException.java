package dev.visualmemory.video.application;

/**
 * The content could not be read from the caller's stream (for example, the client disconnected
 * during an upload); nothing was stored. Unlike its parent, this is not a fault of the storage.
 */
public class VideoContentReadException extends VideoStorageException {

    public VideoContentReadException(String message, Throwable cause) {
        super(message, cause);
    }
}
