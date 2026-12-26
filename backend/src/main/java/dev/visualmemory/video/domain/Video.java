package dev.visualmemory.video.domain;

import dev.visualmemory.folder.domain.FolderId;
import java.time.Instant;
import java.util.Objects;

/**
 * An uploaded video (core.videos). Immutable: every change returns a new instance.
 *
 * <p>The invariants match the constraints of {@code V1__create_videos.sql}, and add one the
 * database does not check: the storage key is always derived from the video's id and format,
 * so two videos can never point at the same file. (The other domain-only rules are in
 * {@link VideoTitle} and {@code IngestionJob}.) {@code format} repeats what the key's extension
 * encodes; it is kept as its own field because it is stored in its own column
 * ({@code content_type}), and the constructor keeps the two consistent.
 *
 * <p>{@code durationMs} is {@code null} until media processing exists (ARCHITECTURE §10.1).
 * {@code folderId} is {@code null} for a video in no folder.
 */
public record Video(
        VideoId id,
        VideoTitle title,
        StorageKey storageKey,
        VideoFormat format,
        long sizeBytes,
        Long durationMs,
        VideoStatus status,
        Instant createdAt,
        FolderId folderId) {

    public Video {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(title, "title is required");
        Objects.requireNonNull(storageKey, "storage key is required");
        Objects.requireNonNull(format, "format is required");
        Objects.requireNonNull(status, "status is required");
        Objects.requireNonNull(createdAt, "created at is required");
        if (!storageKey.equals(StorageKey.forVideo(id, format))) {
            throw new IllegalArgumentException("storage key does not belong to this video and format");
        }
        if (sizeBytes <= 0) {
            throw new IllegalArgumentException("size must be positive");
        }
        if (durationMs != null && durationMs <= 0) {
            throw new IllegalArgumentException("duration must be positive when known");
        }
    }

    /** A newly uploaded video. Its storage key is derived from its id and format. */
    public static Video uploaded(VideoId id, VideoTitle title, VideoFormat format, long sizeBytes, Instant now) {
        return new Video(id, title, StorageKey.forVideo(id, format), format, sizeBytes, null,
                VideoStatus.UPLOADED, now, null);
    }

    /**
     * Returns this video in the next status; the original is unchanged.
     *
     * @throws IllegalStateException if {@link VideoStatus} does not allow the transition
     */
    public Video transitionTo(VideoStatus next) {
        Objects.requireNonNull(next, "next status is required");
        if (!status.canTransitionTo(next)) {
            throw new IllegalStateException("video cannot move from " + status + " to " + next);
        }
        return new Video(id, title, storageKey, format, sizeBytes, durationMs, next, createdAt, folderId);
    }

    /** The same video in this folder, or in none for {@code null}. */
    public Video inFolder(FolderId newFolderId) {
        return new Video(id, title, storageKey, format, sizeBytes, durationMs, status, createdAt, newFolderId);
    }
}
