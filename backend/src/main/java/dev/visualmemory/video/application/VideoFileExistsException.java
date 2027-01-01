package dev.visualmemory.video.application;

/** Another file is already stored under the key. Nothing was written. */
public class VideoFileExistsException extends VideoStorageException {

    public VideoFileExistsException(String message, Throwable cause) {
        super(message, cause);
    }
}
