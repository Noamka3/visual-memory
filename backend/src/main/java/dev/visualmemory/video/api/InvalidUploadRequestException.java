package dev.visualmemory.video.api;

import java.util.Objects;

/**
 * The upload request does not have the required shape: exactly one {@code title} text field and
 * one {@code file} part, nothing else and no query parameters. The message is fixed; names sent
 * by the client are never included.
 */
public class InvalidUploadRequestException extends RuntimeException {

    public enum Reason { MISSING_FIELD, DUPLICATE_FIELD, UNEXPECTED_FIELD, INVALID_FOLDER_ID }

    private final Reason reason;

    public InvalidUploadRequestException(Reason reason) {
        super("upload request does not have the required fields");
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public Reason reason() {
        return reason;
    }
}
