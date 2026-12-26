package dev.visualmemory.video.api;

import dev.visualmemory.video.domain.Video;

/**
 * A video as the catalog lists it. Deliberately without the storage key: where a file is stored
 * is internal.
 *
 * @param durationMs {@code null} until media processing has measured it
 * @param createdAt  ISO-8601 in UTC, for example {@code 2026-12-22T14:13:40.032851Z}
 */
public record VideoSummaryResponse(
        String videoId,
        String title,
        String status,
        String contentType,
        long sizeBytes,
        Long durationMs,
        String createdAt,
        String folderId) {

    static VideoSummaryResponse from(Video video) {
        return new VideoSummaryResponse(
                video.id().value().toString(),
                video.title().value(),
                video.status().name(),
                video.format().mimeType(),
                video.sizeBytes(),
                video.durationMs(),
                video.createdAt().toString(),
                video.folderId() == null ? null : video.folderId().toString());
    }
}
