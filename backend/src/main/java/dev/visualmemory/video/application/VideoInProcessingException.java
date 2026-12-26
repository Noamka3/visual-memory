package dev.visualmemory.video.application;

/** The video cannot be deleted now, because the ai-service is working on it. */
public class VideoInProcessingException extends RuntimeException {

    public VideoInProcessingException() {
        super("video is being processed");
    }
}
