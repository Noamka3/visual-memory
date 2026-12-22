package dev.visualmemory.video.api;

import java.io.IOException;

/**
 * A stored video file could not be read while its content was being sent: it is gone, shorter than
 * promised, or the storage failed. The message is fixed; the cause, when there is one, may name a
 * path and is used for its class name only.
 *
 * <p>A type of its own, so that a storage failure is never mistaken for a client that went away:
 * both reach the exception handler as an {@link IOException} from the same copy loop.
 */
final class StoredFileReadException extends IOException {

    StoredFileReadException(String message) {
        super(message);
    }

    StoredFileReadException(IOException cause) {
        super("the stored file could not be read", cause);
    }
}
