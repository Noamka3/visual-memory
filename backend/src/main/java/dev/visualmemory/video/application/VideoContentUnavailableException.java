package dev.visualmemory.video.application;

/**
 * A video exists in the catalog but its stored file cannot be served: it is missing, is not a
 * regular file, cannot be read, or its size differs from the size recorded at upload.
 *
 * <p>This is a server-side inconsistency, never "not found". The message is fixed; the cause may
 * contain a path: it never reaches a client, and logs name only its class, never its message.
 */
public class VideoContentUnavailableException extends RuntimeException {

    public VideoContentUnavailableException(String message) {
        super(message);
    }

    public VideoContentUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
