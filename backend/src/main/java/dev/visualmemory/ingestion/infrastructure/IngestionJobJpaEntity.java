package dev.visualmemory.ingestion.infrastructure;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * Row of core.ingestion_jobs, column for column (V2__create_ingestion_jobs.sql and
 * V4__number_ingestion_jobs.sql). Infrastructure only; {@link IngestionJobMapper} converts to and from the domain.
 *
 * <p>{@code videoId} is a plain column, not a JPA relationship: a job refers to its video by id,
 * as the domain does, and the database's foreign key guarantees the video exists. The status is
 * kept as its stored text. There are no setters. {@code nullable} mirrors the NOT NULL columns;
 * the CHECK constraints stay in SQL.
 */
@Entity
@Table(name = "ingestion_jobs")
class IngestionJobJpaEntity {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "video_id", nullable = false)
    private UUID videoId;

    @Column(name = "status", nullable = false)
    private String status;

    @Column(name = "submit_attempts", nullable = false)
    private int submitAttempts;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "submitted_at")
    private Instant submittedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Only the database writes this number. It is here for the order of queries; the domain does not know it. */
    @Column(name = "accepted_order", nullable = false, insertable = false, updatable = false)
    private Long acceptedOrder;

    /** For JPA only. */
    protected IngestionJobJpaEntity() {
    }

    IngestionJobJpaEntity(UUID id, UUID videoId, String status, int submitAttempts, Instant nextAttemptAt,
            String lastError, Instant submittedAt, Instant createdAt, Instant updatedAt) {
        this.id = id;
        this.videoId = videoId;
        this.status = status;
        this.submitAttempts = submitAttempts;
        this.nextAttemptAt = nextAttemptAt;
        this.lastError = lastError;
        this.submittedAt = submittedAt;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
    }

    UUID id() {
        return id;
    }

    UUID videoId() {
        return videoId;
    }

    String status() {
        return status;
    }

    int submitAttempts() {
        return submitAttempts;
    }

    Instant nextAttemptAt() {
        return nextAttemptAt;
    }

    String lastError() {
        return lastError;
    }

    Instant submittedAt() {
        return submittedAt;
    }

    Instant createdAt() {
        return createdAt;
    }

    Instant updatedAt() {
        return updatedAt;
    }
}
