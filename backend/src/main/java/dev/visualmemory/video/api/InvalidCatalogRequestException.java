package dev.visualmemory.video.api;

import java.util.Objects;

/**
 * A catalog request is not acceptable as sent. The message is fixed; names and values sent by
 * the client are never included.
 */
public class InvalidCatalogRequestException extends RuntimeException {

    public enum Reason { INVALID_PAGINATION, UNEXPECTED_PARAMETER, INVALID_VIDEO_ID }

    private final Reason reason;

    public InvalidCatalogRequestException(Reason reason) {
        super("catalog request is not acceptable");
        this.reason = Objects.requireNonNull(reason, "reason is required");
    }

    public Reason reason() {
        return reason;
    }
}
