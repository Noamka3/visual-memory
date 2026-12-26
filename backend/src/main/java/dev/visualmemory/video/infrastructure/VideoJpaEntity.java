package dev.visualmemory.video.infrastructure;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * Row of core.videos, column for column (V1__create_videos.sql). Infrastructure only: the
 * domain never sees this class; {@link VideoMapper} converts in both directions.
 *
 * <p>Enum values are kept as the text stored in the database, so the mapping to domain enums
 * happens in one place (the mapper) and an enum can never be written as a number. There are
 * no setters: rows are inserted and read, never changed through this class. {@code nullable}
 * mirrors the NOT NULL columns; the CHECK constraints stay in SQL.
 */
@Entity
@Table(name = "videos")
class VideoJpaEntity {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "title", nullable = false)
    private String title;

    @Column(name = "storage_key", nullable = false)
    private String storageKey;

    @Column(name = "content_type", nullable = false)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "duration_ms")
    private Long durationMs;

    @Column(name = "status", nullable = false)
    private String status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** Null when the video is in no folder. */
    @Column(name = "folder_id")
    private UUID folderId;

    /** For JPA only. */
    protected VideoJpaEntity() {
    }

    VideoJpaEntity(UUID id, String title, String storageKey, String contentType, long sizeBytes, Long durationMs,
            String status, Instant createdAt, UUID folderId) {
        this.id = id;
        this.title = title;
        this.storageKey = storageKey;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.durationMs = durationMs;
        this.status = status;
        this.createdAt = createdAt;
        this.folderId = folderId;
    }

    UUID id() {
        return id;
    }

    String title() {
        return title;
    }

    String storageKey() {
        return storageKey;
    }

    String contentType() {
        return contentType;
    }

    long sizeBytes() {
        return sizeBytes;
    }

    Long durationMs() {
        return durationMs;
    }

    String status() {
        return status;
    }

    Instant createdAt() {
        return createdAt;
    }

    UUID folderId() {
        return folderId;
    }
}
