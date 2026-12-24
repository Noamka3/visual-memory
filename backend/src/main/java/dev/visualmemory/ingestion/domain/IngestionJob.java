package dev.visualmemory.ingestion.domain;

import dev.visualmemory.video.domain.VideoId;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * A request to index a video (core.ingestion_jobs). Immutable.
 *
 * <p>The invariants match the constraints of {@code V2__create_ingestion_jobs.sql}, and add one
 * the database does not check: SUBMITTED, PROCESSING and SUCCEEDED can only be reached through
 * an accepted submission (ARCHITECTURE §5.2), which records {@code submittedAt}. Operations
 * that move a job through its lifecycle (claim, submit, retry, fail) belong to the dispatcher
 * in Phase 2, together with the retry policy; they must follow {@link JobStatus}.
 *
 * @param nextAttemptAt when the job is next due; required while PENDING
 * @param lastError     the last failure: at most {@value #MAX_ERROR_LENGTH} characters, without
 *                      NUL (PostgreSQL rejects it) or unpaired surrogates (the driver would
 *                      silently store them as {@code ?}); the caller sanitizes remote error text
 * @param submittedAt   when the ai-service last accepted the job; required once submitted
 */
public record IngestionJob(
        JobId id,
        VideoId videoId,
        JobStatus status,
        int submitAttempts,
        Instant nextAttemptAt,
        String lastError,
        Instant submittedAt,
        Instant createdAt,
        Instant updatedAt) {

    public static final int MAX_ERROR_LENGTH = 2000;

    private static final Set<JobStatus> SUBMITTED_STATES =
            EnumSet.of(JobStatus.SUBMITTED, JobStatus.PROCESSING, JobStatus.SUCCEEDED);

    public IngestionJob {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(videoId, "video id is required");
        Objects.requireNonNull(status, "status is required");
        Objects.requireNonNull(createdAt, "created at is required");
        Objects.requireNonNull(updatedAt, "updated at is required");
        if (submitAttempts < 0) {
            throw new IllegalArgumentException("submit attempts must not be negative");
        }
        if (status == JobStatus.PENDING && nextAttemptAt == null) {
            throw new IllegalArgumentException("a pending job needs a next attempt time");
        }
        if (lastError != null) {
            requireStorableError(lastError);
        }
        if (SUBMITTED_STATES.contains(status) && submittedAt == null) {
            throw new IllegalArgumentException("a " + status + " job needs a submission time");
        }
        if (updatedAt.isBefore(createdAt)) {
            throw new IllegalArgumentException("updated at must not be before created at");
        }
    }

    private static void requireStorableError(String lastError) {
        if (lastError.codePointCount(0, lastError.length()) > MAX_ERROR_LENGTH) {
            throw new IllegalArgumentException("last error must be at most " + MAX_ERROR_LENGTH + " characters");
        }
        boolean storable = lastError.codePoints()
                .noneMatch(codePoint -> codePoint == 0 || Character.getType(codePoint) == Character.SURROGATE);
        if (!storable) {
            throw new IllegalArgumentException("last error must be valid Unicode text without NUL");
        }
    }

    /**
     * A new job for an uploaded video: PENDING and due immediately, with no attempts yet.
     * It is committed in the same transaction as the video (ARCHITECTURE §5).
     */
    public static IngestionJob pendingFor(JobId id, VideoId videoId, Instant now) {
        return new IngestionJob(id, videoId, JobStatus.PENDING, 0, now, null, null, now, now);
    }

    /** Leaves out {@code lastError}: it is text from another service, which may quote anything. */
    @Override
    public String toString() {
        return "IngestionJob[id=" + id + ", videoId=" + videoId + ", status=" + status
                + ", submitAttempts=" + submitAttempts + ", nextAttemptAt=" + nextAttemptAt
                + ", submittedAt=" + submittedAt + ", createdAt=" + createdAt + ", updatedAt=" + updatedAt + "]";
    }
}
