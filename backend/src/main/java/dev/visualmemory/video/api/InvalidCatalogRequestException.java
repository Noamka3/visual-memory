package dev.visualmemory.video.api;

import java.util.Objects;

/**
 * A catalog or content request is not acceptable as sent. The message is fixed; names and values sent by
 * the client are never included.
 */
public class InvalidCatalogRequestException extends RuntimeException {

    public enum Reason {
        INVALID_PAGINATION, UNEXPECTED_PARAMETER, INVALID_VIDEO_ID, INVALID_FOLDER_ID, INVALID_TITLE,
        INVALID_TITLE_SEARCH, INVALID_RANGE
    }

    private final Reason reason;

    public InvalidCatalogRequestException(Reason reason) {
        super("request is not acceptable");
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public Reason reason() {
        return reason;
    }
}
