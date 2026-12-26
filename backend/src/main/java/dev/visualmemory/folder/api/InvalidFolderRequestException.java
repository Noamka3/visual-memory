package dev.visualmemory.folder.api;

import java.util.Objects;

/** The request is not acceptable. The reason is a fixed value and never quotes the request. */
public class InvalidFolderRequestException extends RuntimeException {

    public enum Reason { INVALID_FOLDER_ID, INVALID_FOLDER_NAME, UNEXPECTED_PARAMETER }

    private final Reason reason;

    public InvalidFolderRequestException(Reason reason) {
        super("request is not acceptable");
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public Reason reason() {
        return reason;
    }
}
