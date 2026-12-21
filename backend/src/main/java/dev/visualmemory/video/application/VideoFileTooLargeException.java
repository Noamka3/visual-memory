package dev.visualmemory.video.application;

/**
 * The content was larger than the accepted maximum; nothing was stored. A client response uses
 * {@link #maxBytes()}, not this exception's message.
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
