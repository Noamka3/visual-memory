package dev.visualmemory.video.application;

/** The server cannot take one more upload now. Nothing of it was received yet. */
public class UploadRefusedException extends RuntimeException {

    public enum Reason { TOO_MANY_UPLOADS, NOT_ENOUGH_DISK_SPACE }

    private final Reason reason;

    public UploadRefusedException(Reason reason) {
        super("upload refused: " + reason);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
