package dev.visualmemory.video.application;

import java.util.Objects;

/**
 * An upload failed validation; nothing was read beyond the first bytes and nothing was stored.
 *
 * <p>Messages are fixed texts and never contain the submitted title, content type or content.
 */
public class VideoUploadRejectedException extends RuntimeException {

    /** Why an upload was rejected; the API layer maps each reason to an HTTP status. */
    public enum Reason {
        INVALID_TITLE,
        UNSUPPORTED_CONTENT_TYPE,
        EMPTY_FILE,
        UNRECOGNIZED_CONTENT,
        CONTENT_TYPE_MISMATCH
    }

    private final Reason reason;

    public VideoUploadRejectedException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public Reason reason() {
        return reason;
    }
}
