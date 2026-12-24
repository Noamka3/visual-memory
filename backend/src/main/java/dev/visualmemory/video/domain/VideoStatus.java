package dev.visualmemory.video.domain;

import java.util.Set;

/**
 * Lifecycle of a video (core.videos.status). The video mirrors its latest ingestion job
 * (ARCHITECTURE §5.2): UPLOADED until its job starts processing, then PROCESSING, and finally
 * INDEXED or FAILED. A job can also fail before processing starts, so UPLOADED may go
 * straight to FAILED. INDEXED and FAILED are final; re-indexing is not designed yet.
 */
public enum VideoStatus {
    UPLOADED,
    PROCESSING,
    INDEXED,
    FAILED;

    public boolean canTransitionTo(VideoStatus next) {
        return allowedNext().contains(next);
    }

    private Set<VideoStatus> allowedNext() {
        return switch (this) {
            case UPLOADED -> Set.of(PROCESSING, FAILED);
            case PROCESSING -> Set.of(INDEXED, FAILED);
            case INDEXED, FAILED -> Set.of();
        };
    }
}
