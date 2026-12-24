package dev.visualmemory.video.application;

/**
 * The content could not be read from the caller's stream; nothing was stored. Unlike its parent,
 * this is not a fault of the video storage.
 *
 * <p>In the HTTP upload that stream is the container's temporary copy of the file part. A client
 * that disconnects mid-upload therefore fails the multipart parsing, which is classified as the
 * client's fault (ARCHITECTURE §11.5); it does not cause this exception.
 */
public class VideoContentReadException extends VideoStorageException {

    public VideoContentReadException(String message, Throwable cause) {
        super(message, cause);
    }
}
