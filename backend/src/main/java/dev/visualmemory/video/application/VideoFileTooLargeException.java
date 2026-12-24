package dev.visualmemory.video.application;

/**
 * The content was larger than the accepted maximum; nothing was stored. The client's response is
 * a fixed text: neither this message nor {@link #maxBytes()} is sent.
 */
public class VideoFileTooLargeException extends VideoStorageException {

    private final long maxBytes;

    public VideoFileTooLargeException(long maxBytes) {
        super("video file is larger than " + maxBytes + " bytes");
        this.maxBytes = maxBytes;
    }

    public long maxBytes() {
        return maxBytes;
    }
}
