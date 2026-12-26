package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.ingestion.domain.JobStatus;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoStatus;
import dev.visualmemory.video.domain.VideoTitle;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Keeps the domain rules and the core schema in step, in both directions:
 * whatever the domain accepts, the database stores; whatever the database rejects
 * (the cases of {@link CoreSchemaMigrationTest}, plus text PostgreSQL cannot store faithfully),
 * the domain rejects too, with an {@link IllegalArgumentException} from its own validation.
 *
 * <p>Unknown {@code status} and {@code content_type} strings are not covered here: turning a
 * database string into an enum is the mapper's job, and is tested with the mapper.
 *
 * <p>Rows are written with plain JDBC; the JPA mapping is tested in its own step.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class DomainSchemaAlignmentTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;

    @ParameterizedTest
    @EnumSource(VideoFormat.class)
    void databaseStoresAnUploadedVideoWithItsPendingJob(VideoFormat format) {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("Domain video"), format, 1, NOW);
        IngestionJob job = IngestionJob.pendingFor(JobId.newId(), video.id(), NOW);

        insert(video);
        insert(job);

        assertThat(jdbc.queryForObject("select count(*) from ingestion_jobs where id = ?", Integer.class,
                job.id().value())).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"A", "כותרת בעברית", "   padded   "})
    void databaseStoresEveryTitleTheDomainAccepts(String title) {
        insert(videoTitled(title));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\u00A0Title\u00A0", "A\u200BB", "\uD83C\uDFAC כותרת \uD83C\uDFAC", "Ünïcödé ✓", "日本語のタイトル"
    })
    void databaseStoresUnusualTitlesTheDomainAccepts(String title) {
        Video video = videoTitled(title);
        insert(video);

        assertThat(jdbc.queryForObject("select title from videos where id = ?", String.class, video.id().value()))
                .isEqualTo(title);
    }

    @Test
    void databaseStoresTitlesAtTheDomainLengthLimit() {
        insert(videoTitled("x".repeat(VideoTitle.MAX_LENGTH)));
        insert(videoTitled("\uD83C\uDFAC".repeat(VideoTitle.MAX_LENGTH)));
        insert(videoTitled("  " + "x".repeat(VideoTitle.MAX_LENGTH) + "  "));
    }

    @ParameterizedTest
    @EnumSource(VideoStatus.class)
    void databaseStoresEveryVideoStatus(VideoStatus status) {
        VideoId id = VideoId.newId();
        insert(new Video(id, new VideoTitle("t"), StorageKey.forVideo(id, VideoFormat.MP4), VideoFormat.MP4,
                1, 1L, status, NOW, null));
    }

    @ParameterizedTest
    @EnumSource(JobStatus.class)
    void databaseStoresEveryJobStatus(JobStatus status) {
        Video video = videoTitled("t");
        insert(video);
        Instant nextAttempt = status == JobStatus.PENDING ? NOW : null;
        insert(new IngestionJob(JobId.newId(), video.id(), status, 3, nextAttempt,
                "e".repeat(IngestionJob.MAX_ERROR_LENGTH), NOW, NOW, NOW.plusSeconds(1)));
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("invalidVideoValuesTheDomainValidates")
    void domainRejectsEveryVideoValueTheDatabaseRejects(String column, Object value, String constraint) {
        assertThatThrownBy(() -> buildVideo(column, value)).as(constraint)
                .isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("invalidJobValuesTheDomainValidates")
    void domainRejectsEveryJobValueTheDatabaseRejects(String column, Object value, String constraint) {
        assertThatThrownBy(() -> buildJob(column, value)).as(constraint)
                .isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void domainRejectsAPendingJobWithoutADueTimeLikeTheDatabase() {
        // The database side is CoreSchemaMigrationTest.IngestionJobs#rejectsAPendingJobWithoutADueTime.
        assertThatThrownBy(() -> new IngestionJob(JobId.newId(), VideoId.newId(), JobStatus.PENDING, 0, null, null,
                null, NOW, NOW)).isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void databaseRejectsNulInTextAndSoDoesTheDomain() {
        Video video = videoTitled("t");
        insert(video);
        IngestionJob valid = IngestionJob.pendingFor(JobId.newId(), video.id(), NOW);
        insert(valid);

        assertThatThrownBy(() -> jdbc.update("update ingestion_jobs set last_error = ? where id = ?", "a\u0000b",
                valid.id().value())).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> new IngestionJob(valid.id(), video.id(), JobStatus.FAILED, 1, null, "a\u0000b",
                null, NOW, NOW)).isExactlyInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void databaseWouldCorruptUnpairedSurrogatesSoTheDomainRejectsThem() {
        String unpaired = "a\uD800b";

        String stored = jdbc.queryForObject("select ?::text", String.class, unpaired);

        assertThat(stored).as("the driver replaces the unpaired surrogate").isEqualTo("a?b");
        assertThatThrownBy(() -> new VideoTitle(unpaired)).isExactlyInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new IngestionJob(JobId.newId(), VideoId.newId(), JobStatus.FAILED, 1, null,
                unpaired, null, NOW, NOW)).isExactlyInstanceOf(IllegalArgumentException.class);
    }

    static Stream<Arguments> invalidVideoValuesTheDomainValidates() {
        return CoreSchemaMigrationTest.invalidVideoValues().filter(DomainSchemaAlignmentTest::validatedByTheDomain);
    }

    static Stream<Arguments> invalidJobValuesTheDomainValidates() {
        return CoreSchemaMigrationTest.invalidJobValues().filter(DomainSchemaAlignmentTest::validatedByTheDomain);
    }

    /** Enum columns are mapped from strings by the mapper, not validated by the domain. */
    private static boolean validatedByTheDomain(Arguments arguments) {
        Object column = arguments.get()[0];
        return !column.equals("status") && !column.equals("content_type");
    }

    /** Builds a video from the database's column name and value, the way a mapper would. */
    private static Video buildVideo(String column, Object value) {
        VideoId id = VideoId.newId();
        String title = "t";
        String storageKey = StorageKey.forVideo(id, VideoFormat.MP4).value();
        long size = 1;
        Long duration = null;
        switch (column) {
            case "title" -> title = (String) value;
            case "storage_key" -> storageKey = (String) value;
            case "size_bytes" -> size = (Long) value;
            case "duration_ms" -> duration = (Long) value;
            default -> throw new AssertionError("unexpected column " + column);
        }
        return new Video(id, new VideoTitle(title), new StorageKey(storageKey), VideoFormat.MP4, size, duration,
                VideoStatus.UPLOADED, NOW, null);
    }

    private static IngestionJob buildJob(String column, Object value) {
        int attempts = 0;
        String lastError = null;
        Instant updatedAt = NOW;
        switch (column) {
            case "submit_attempts" -> attempts = (Integer) value;
            case "last_error" -> lastError = (String) value;
            case "updated_at" -> updatedAt = ((OffsetDateTime) value).toInstant();
            default -> throw new AssertionError("unexpected column " + column);
        }
        return new IngestionJob(JobId.newId(), VideoId.newId(), JobStatus.PENDING, attempts, NOW, lastError, null, NOW,
                updatedAt);
    }

    private static Video videoTitled(String title) {
        return Video.uploaded(VideoId.newId(), new VideoTitle(title), VideoFormat.MP4, 1, NOW);
    }

    private void insert(Video video) {
        jdbc.update("""
                insert into videos (id, title, storage_key, content_type, size_bytes, duration_ms, status, created_at)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                video.id().value(), video.title().value(), video.storageKey().value(), video.format().mimeType(),
                video.sizeBytes(), video.durationMs(), video.status().name(), Timestamp.from(video.createdAt()));
    }

    private void insert(IngestionJob job) {
        jdbc.update("""
                insert into ingestion_jobs (id, video_id, status, submit_attempts, next_attempt_at, last_error,
                                            submitted_at, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                job.id().value(), job.videoId().value(), job.status().name(), job.submitAttempts(),
                timestamp(job.nextAttemptAt()), job.lastError(), timestamp(job.submittedAt()),
                Timestamp.from(job.createdAt()), Timestamp.from(job.updatedAt()));
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }
}
