package dev.visualmemory.ingestion.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.ingestion.domain.JobStatus;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link JpaIngestionJobRepository} against an isolated PostgreSQL: round trip, latest job,
 * constraints, and adding a video and its job in one transaction as the upload will.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class JpaIngestionJobRepositoryTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00.123456Z");

    @Autowired
    private IngestionJobRepository jobs;

    @Autowired
    private VideoRepository videos;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transaction;

    @BeforeEach
    @AfterEach
    void emptyTables() {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
    }

    @Test
    void readsBackExactlyTheJobThatWasAdded() {
        Video video = addVideo();
        IngestionJob job = IngestionJob.pendingFor(JobId.newId(), video.id(), T0);

        jobs.add(job);

        assertThat(jobs.findLatestForVideo(video.id())).contains(job);
    }

    @Test
    void readsBackEveryOptionalColumn() {
        Video video = addVideo();
        IngestionJob processing = new IngestionJob(JobId.newId(), video.id(), JobStatus.PROCESSING, 3, null,
                "ai-service timed out; retried", T0.plusSeconds(5), T0, T0.plusSeconds(9));

        jobs.add(processing);

        assertThat(jobs.findLatestForVideo(video.id())).contains(processing);
        var row = jdbc.queryForMap("""
                select video_id, status, submit_attempts, next_attempt_at, last_error,
                       to_char(submitted_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') as submitted_at,
                       to_char(created_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') as created_at,
                       to_char(updated_at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') as updated_at
                from ingestion_jobs where id = ?
                """, processing.id().value());
        assertThat(row)
                .containsEntry("video_id", video.id().value())
                .containsEntry("status", "PROCESSING")
                .containsEntry("submit_attempts", 3)
                .containsEntry("next_attempt_at", null)
                .containsEntry("last_error", "ai-service timed out; retried")
                .containsEntry("submitted_at", "2026-01-01T12:00:05.123456Z")
                .containsEntry("created_at", "2026-01-01T12:00:00.123456Z")
                .containsEntry("updated_at", "2026-01-01T12:00:09.123456Z");
    }

    @Test
    void storesALastErrorOfTheMaximumLengthInSupplementaryCharacters() {
        // 2000 code points, 4000 UTF-16 units: the domain and PostgreSQL's char_length both count 2000.
        Video video = addVideo();
        String error = "\uD83C\uDFAC".repeat(IngestionJob.MAX_ERROR_LENGTH);
        IngestionJob failed = new IngestionJob(JobId.newId(), video.id(), JobStatus.FAILED, 1, null, error, null, T0,
                T0);

        jobs.add(failed);

        assertThat(jobs.findLatestForVideo(video.id())).map(IngestionJob::lastError).contains(error);
    }

    @Test
    void findsTheMostRecentlyAddedJob() {
        Video video = addVideo();
        jobs.add(IngestionJob.pendingFor(JobId.newId(), video.id(), T0));
        jobs.add(IngestionJob.pendingFor(JobId.newId(), video.id(), T0.plusSeconds(30)));
        IngestionJob newest = IngestionJob.pendingFor(JobId.newId(), video.id(), T0.plusSeconds(60));
        jobs.add(newest);

        assertThat(jobs.findLatestForVideo(video.id())).contains(newest);
    }

    @Test
    void aClockThatWentBackDoesNotMakeAnOldJobTheLatest() {
        Video video = addVideo();
        jobs.add(IngestionJob.pendingFor(JobId.newId(), video.id(), T0));
        IngestionJob newest = IngestionJob.pendingFor(JobId.newId(), video.id(), T0.minusSeconds(3600));
        jobs.add(newest);

        assertThat(jobs.findLatestForVideo(video.id())).contains(newest);
    }

    @Test
    void aJobThatWasRolledBackLeavesTheOrderAsItIs() {
        Video video = addVideo();
        IngestionJob first = IngestionJob.pendingFor(JobId.newId(), video.id(), T0);
        jobs.add(first);

        transaction.executeWithoutResult(status -> {
            jobs.add(IngestionJob.pendingFor(JobId.newId(), video.id(), T0));
            status.setRollbackOnly();
        });
        assertThat(jobs.findLatestForVideo(video.id())).contains(first);

        IngestionJob next = IngestionJob.pendingFor(JobId.newId(), video.id(), T0);
        jobs.add(next);
        assertThat(jobs.findLatestForVideo(video.id())).contains(next);
    }

    @Test
    void ofJobsWithTheSameTimeTheLastOneAddedIsTheLatestWhateverItsId() {
        Video video = addVideo();
        List<IngestionJob> sameTime = IntStream.range(0, 4)
                .mapToObj(i -> IngestionJob.pendingFor(new JobId(UUID.randomUUID()), video.id(), T0))
                .toList();

        for (IngestionJob job : sameTime) {
            jobs.add(job);
            assertThat(jobs.findLatestForVideo(video.id())).contains(job);
        }
    }

    @Test
    void ignoresOtherVideosJobs() {
        Video video = addVideo();
        Video other = addVideo();
        IngestionJob own = IngestionJob.pendingFor(JobId.newId(), video.id(), T0);
        jobs.add(own);
        jobs.add(IngestionJob.pendingFor(JobId.newId(), other.id(), T0.plusSeconds(60)));

        assertThat(jobs.findLatestForVideo(video.id())).contains(own);
    }

    @Test
    void findsNothingForAVideoWithoutJobs() {
        assertThat(jobs.findLatestForVideo(addVideo().id())).isEmpty();
    }

    @Test
    void aDuplicateIdFailsAndLeavesTheExistingJobUnchanged() {
        Video video = addVideo();
        JobId id = JobId.newId();
        IngestionJob original = IngestionJob.pendingFor(id, video.id(), T0);
        IngestionJob impostor = new IngestionJob(id, video.id(), JobStatus.FAILED, 5, null, "overwritten?", null, T0,
                T0.plusSeconds(1));
        jobs.add(original);

        assertThatThrownBy(() -> jobs.add(impostor)).isInstanceOf(DataIntegrityViolationException.class);

        assertThat(jobs.findLatestForVideo(video.id())).contains(original);
    }

    @Test
    void aJobForAMissingVideoFails() {
        IngestionJob orphan = IngestionJob.pendingFor(JobId.newId(), VideoId.newId(), T0);

        assertThatThrownBy(() -> jobs.add(orphan)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aVideoAndItsJobCommitTogetherInOneTransaction() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 10, T0);
        IngestionJob job = IngestionJob.pendingFor(JobId.newId(), video.id(), T0);

        transaction.executeWithoutResult(status -> {
            videos.add(video);
            jobs.add(job);
        });

        assertThat(videos.findById(video.id())).contains(video);
        assertThat(jobs.findLatestForVideo(video.id())).contains(job);
    }

    @Test
    void aFailingJobRollsBackItsVideoInTheSameTransaction() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 10, T0);
        IngestionJob jobForAnotherVideo = IngestionJob.pendingFor(JobId.newId(), VideoId.newId(), T0);

        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            videos.add(video);
            jobs.add(jobForAnotherVideo);
        })).isInstanceOf(DataIntegrityViolationException.class);

        assertThat(videos.findById(video.id())).isEmpty();
    }

    @Test
    void aConstraintViolationSurfacesFromAddAndMakesTheTransactionARollback() {
        IngestionJob orphan = IngestionJob.pendingFor(JobId.newId(), VideoId.newId(), T0);

        // add() itself throws, inside the transaction; the transaction can then only roll back.
        assertThatThrownBy(() -> transaction.executeWithoutResult(status ->
                assertThatThrownBy(() -> jobs.add(orphan)).isInstanceOf(DataIntegrityViolationException.class)))
                .isInstanceOf(UnexpectedRollbackException.class);
    }

    private Video addVideo() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 10, T0);
        videos.add(video);
        return video;
    }
}
