package dev.visualmemory.ingestion.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.ingestion.domain.JobStatus;
import dev.visualmemory.video.domain.VideoId;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class IngestionJobMapperTest {

    private static final Instant CREATED = Instant.parse("2026-01-01T12:00:00.000001Z");
    private static final Instant LATER = Instant.parse("2026-01-01T12:05:00.654321Z");

    @Test
    void writesEveryColumnAsTheDatabaseExpects() {
        JobId id = JobId.newId();
        VideoId videoId = VideoId.newId();
        IngestionJob job = new IngestionJob(id, videoId, JobStatus.PROCESSING, 2, null, "timeout", LATER, CREATED,
                LATER);

        IngestionJobJpaEntity entity = IngestionJobMapper.toEntity(job);

        assertThat(entity.id()).isEqualTo(id.value());
        assertThat(entity.videoId()).isEqualTo(videoId.value());
        assertThat(entity.status()).isEqualTo("PROCESSING");
        assertThat(entity.submitAttempts()).isEqualTo(2);
        assertThat(entity.nextAttemptAt()).isNull();
        assertThat(entity.lastError()).isEqualTo("timeout");
        assertThat(entity.submittedAt()).isEqualTo(LATER);
        assertThat(entity.createdAt()).isEqualTo(CREATED);
        assertThat(entity.updatedAt()).isEqualTo(LATER);
    }

    @ParameterizedTest
    @EnumSource(JobStatus.class)
    void roundTripsEveryStatus(JobStatus status) {
        Instant nextAttempt = status == JobStatus.PENDING ? LATER : null;
        IngestionJob job = new IngestionJob(JobId.newId(), VideoId.newId(), status, 1, nextAttempt, null, CREATED,
                CREATED, LATER);

        assertThat(IngestionJobMapper.toDomain(IngestionJobMapper.toEntity(job))).isEqualTo(job);
    }

    @Test
    void roundTripsANewPendingJob() {
        IngestionJob job = IngestionJob.pendingFor(JobId.newId(), VideoId.newId(), CREATED);
        assertThat(IngestionJobMapper.toDomain(IngestionJobMapper.toEntity(job))).isEqualTo(job);
    }

    @Test
    void truncatesEveryTimestampToMicroseconds() {
        Instant created = Instant.parse("2026-01-01T12:00:00.000001999Z");
        Instant later = Instant.parse("2026-01-01T12:05:00.654321999Z");
        IngestionJob job = new IngestionJob(JobId.newId(), VideoId.newId(), JobStatus.PENDING, 1, later, null, later,
                created, later);

        IngestionJobJpaEntity entity = IngestionJobMapper.toEntity(job);

        assertThat(entity.nextAttemptAt()).isEqualTo(LATER);
        assertThat(entity.submittedAt()).isEqualTo(LATER);
        assertThat(entity.createdAt()).isEqualTo(CREATED);
        assertThat(entity.updatedAt()).isEqualTo(LATER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CANCELLED", "pending", ""})
    void rejectsAStoredStatusThatIsNotKnown(String status) {
        IngestionJobJpaEntity entity = new IngestionJobJpaEntity(UUID.randomUUID(), UUID.randomUUID(), status, 0,
                CREATED, null, null, CREATED, CREATED);

        assertThatIllegalStateException().isThrownBy(() -> IngestionJobMapper.toDomain(entity))
                .withMessage("stored status is not a known job status");
    }
}
