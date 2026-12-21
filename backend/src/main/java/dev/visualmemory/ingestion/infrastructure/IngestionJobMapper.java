package dev.visualmemory.ingestion.infrastructure;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.ingestion.domain.JobStatus;
import dev.visualmemory.video.domain.VideoId;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;

/**
 * Converts between {@link IngestionJob} and {@link IngestionJobJpaEntity}.
 *
 * <ul>
 *   <li>The status is written by name, the text the database's CHECK constraint allows.</li>
 *   <li>Timestamps are truncated to microseconds, the precision of PostgreSQL's
 *       {@code timestamptz}, so what is stored is exactly what reads back (a job with finer
 *       precision reads back truncated). Truncation never reverses the order of two instants, so
 *       {@code updatedAt >= createdAt} still holds.</li>
 *   <li>Reading goes through the domain constructor; an unknown status is reported as a data
 *       error ({@link IllegalStateException}).</li>
 * </ul>
 */
final class IngestionJobMapper {

    private IngestionJobMapper() {
    }

    static IngestionJobJpaEntity toEntity(IngestionJob job) {
        return new IngestionJobJpaEntity(
                job.id().value(),
                job.videoId().value(),
                job.status().name(),
                job.submitAttempts(),
                toDatabasePrecision(job.nextAttemptAt()),
                job.lastError(),
                toDatabasePrecision(job.submittedAt()),
                toDatabasePrecision(job.createdAt()),
                toDatabasePrecision(job.updatedAt()));
    }

    static IngestionJob toDomain(IngestionJobJpaEntity entity) {
        return new IngestionJob(
                new JobId(entity.id()),
                new VideoId(entity.videoId()),
                statusOf(entity.status()),
                entity.submitAttempts(),
                entity.nextAttemptAt(),
                entity.lastError(),
                entity.submittedAt(),
                entity.createdAt(),
                entity.updatedAt());
    }

    /** Null-safe: some job timestamps are optional. */
    private static Instant toDatabasePrecision(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
    }

    private static JobStatus statusOf(String status) {
        return Arrays.stream(JobStatus.values())
                .filter(candidate -> candidate.name().equals(status))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("stored status is not a known job status"));
    }
}
