package dev.visualmemory.video.application;

/** No video has the requested id. The message is fixed and never contains the id. */
public class VideoNotFoundException extends RuntimeException {

    public VideoNotFoundException() {
        super("video not found");
    }
}
