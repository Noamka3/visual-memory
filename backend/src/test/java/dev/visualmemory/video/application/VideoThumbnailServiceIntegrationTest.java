package dev.visualmemory.video.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.visualmemory.aiservice.AiServiceJob;
import dev.visualmemory.aiservice.AiServiceJobClient;
import dev.visualmemory.aiservice.AiServiceJobStatus;
import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.ingestion.domain.JobStatus;
import dev.visualmemory.support.DatabaseLog;
import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * {@link VideoThumbnailService} against a real PostgreSQL: which picture a video has after several
 * transactions met. Only the ai-service is made up.
 *
 * <p>Two rules are shown (ARCHITECTURE §11.9):
 * <ul>
 *   <li>A: the picture of an older job never replaces that of a newer one.</li>
 *   <li>B: once a newer job is committed, no picture of an older one is stored any more. This also needs
 *       whoever creates the job to lock the video first.</li>
 * </ul>
 *
 * <p>No test waits a fixed time. A step of another thread runs at a fixed place of the transfer, and "it
 * waits for the lock" is read from PostgreSQL.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
@Timeout(60)
class VideoThumbnailServiceIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07Z");
    private static final byte[] FIRST_JPEG = jpegWith("first");
    private static final byte[] SECOND_JPEG = jpegWith("second");
    private static final long PATIENCE_SECONDS = 20;
    private static final Step NOTHING = () -> { };

    @Autowired
    private VideoRepository videos;

    @Autowired
    private IngestionJobRepository jobs;

    @Autowired
    private VideoThumbnailRepository thumbnails;

    @Autowired
    private VideoCatalogService catalog;

    @Autowired
    private VideoDeletionService deletion;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PostgreSQLContainer postgres;

    private final ExecutorService otherThread = Executors.newSingleThreadExecutor();

    @BeforeEach
    void emptyTables() {
        jdbc.update("delete from video_thumbnails");
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
    }

    @AfterEach
    void stopTheOtherThreadAndEmptyTables() throws InterruptedException {
        otherThread.shutdownNow();
        assertThat(otherThread.awaitTermination(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
        emptyTables();
    }

    // --- One transfer after the other

    @Test
    void storesThePictureOnceAndKeepsItWhenTheJobHasAnotherOneLater() {
        VideoId video = addVideo();
        JobId job = addJob(video);

        assertThat(transfer(video, job, FIRST_JPEG)).isTrue();
        assertThat(transfer(video, job, SECOND_JPEG)).isFalse();

        assertThat(pictureOf(video)).isEqualTo(FIRST_JPEG);
    }

    @Test
    void theLatestJobReplacesThePictureAndAnOlderOneNeverDoes() {
        VideoId video = addVideo();
        JobId older = addJob(video);
        transfer(video, older, FIRST_JPEG);
        JobId newer = addJob(video);

        assertThat(transfer(video, newer, SECOND_JPEG)).isTrue();
        assertThat(thumbnails.findSourceJob(video)).contains(newer);
        assertThat(transfer(video, older, FIRST_JPEG)).isFalse();

        assertThat(pictureOf(video)).isEqualTo(SECOND_JPEG);
        assertThat(thumbnails.findSourceJob(video)).contains(newer);
    }

    /** A new attempt that has not found a picture yet, or never will. */
    @Test
    void aNewerJobWithoutAPictureLeavesTheOldOne() {
        VideoId video = addVideo();
        transfer(video, addJob(video), FIRST_JPEG);
        JobId newer = addJob(video);

        VideoThumbnailService service = service(clientThat(NOTHING, null), thumbnails);

        assertThat(service.transfer(state(video, newer))).isFalse();
        assertThat(pictureOf(video)).isEqualTo(FIRST_JPEG);
    }

    @Test
    void ofTwoTransfersOfOneJobTheSecondLeavesThePictureOfTheFirst() {
        VideoId video = addVideo();
        JobId job = addJob(video);
        AiServiceJobClient overtaken = clientThat(() -> transfer(video, job, FIRST_JPEG), SECOND_JPEG);

        assertThat(service(overtaken, thumbnails).transfer(state(video, job))).isFalse();

        assertThat(pictureOf(video)).isEqualTo(FIRST_JPEG);
    }

    // --- Failures

    @Test
    void aRefusedPictureLeavesTheOldOne() {
        VideoId video = addVideo();
        transfer(video, addJob(video), FIRST_JPEG);
        JobId newer = addJob(video);

        assertThatThrownBy(() -> transfer(video, newer, "no picture".getBytes(StandardCharsets.US_ASCII)))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(pictureOf(video)).isEqualTo(FIRST_JPEG);
        assertThat(transfer(video, newer, SECOND_JPEG)).as("a later attempt").isTrue();
        assertThat(pictureOf(video)).isEqualTo(SECOND_JPEG);
    }

    @Test
    void aFailureAfterSavingAndBeforeTheCommitLeavesTheOldOne() {
        VideoId video = addVideo();
        transfer(video, addJob(video), FIRST_JPEG);
        JobId newer = addJob(video);
        IllegalStateException failure = new IllegalStateException("stopped");
        VideoThumbnailRepository failsAfterSaving = new StepsAroundSaving(NOTHING, () -> {
            throw failure;
        });

        assertThatThrownBy(() -> service(clientWith(SECOND_JPEG), failsAfterSaving).transfer(state(video, newer)))
                .isSameAs(failure);

        assertThat(pictureOf(video)).isEqualTo(FIRST_JPEG);
        assertThat(transfer(video, newer, SECOND_JPEG)).as("a later attempt").isTrue();
    }

    // --- Meeting others

    @Test
    void theDownloadHoldsNoTransaction() {
        VideoId video = addVideo();
        JobId job = addJob(video);
        List<Boolean> activeWhileDownloading = new ArrayList<>();
        AiServiceJobClient client = clientThat(
                () -> activeWhileDownloading.add(TransactionSynchronizationManager.isActualTransactionActive()),
                FIRST_JPEG);

        assertThat(service(client, thumbnails).transfer(state(video, job))).isTrue();

        assertThat(activeWhileDownloading).containsExactly(false);
    }

    @Test
    void aVideoDeletedDuringTheDownloadGetsNoPicture() {
        VideoId video = addVideo();
        JobId job = addJob(video);
        AiServiceJobClient client = clientThat(() -> deletion.delete(video), FIRST_JPEG);

        assertThat(service(client, thumbnails).transfer(state(video, job))).isFalse();

        assertThat(numberOfPictures()).isZero();
    }

    @Test
    void aDeletionWaitsForThePictureAndThenRemovesIt() throws Exception {
        VideoId video = addVideo();
        JobId job = addJob(video);
        List<Future<?>> waiting = new ArrayList<>();
        VideoThumbnailRepository steps = new StepsAroundSaving(NOTHING, () -> {
            waiting.add(otherThread.submit(() -> deletion.delete(video)));
            untilSomeoneWaitsForALock();
        });

        assertThat(service(clientWith(FIRST_JPEG), steps).transfer(state(video, job))).isTrue();
        waiting.getFirst().get(PATIENCE_SECONDS, TimeUnit.SECONDS);

        assertThat(videos.findById(video)).isEmpty();
        assertThat(numberOfPictures()).isZero();
    }

    /**
     * Rule A holds although the creator of the new job breaks the rule to lock first. Rule B does not: the
     * new job is committed between the decision and the commit, and the older picture is stored after it.
     */
    @Test
    void withoutALockANewJobSlipsInButItsOwnPictureStillWins() {
        VideoId video = addVideo();
        JobId older = addJob(video);
        List<JobId> newer = new ArrayList<>();
        VideoThumbnailRepository steps = new StepsAroundSaving(
                () -> newer.add(otherThread.submit(() -> addJob(video)).get(PATIENCE_SECONDS, TimeUnit.SECONDS)),
                NOTHING);

        assertThat(service(clientWith(FIRST_JPEG), steps).transfer(state(video, older))).isTrue();
        assertThat(latestJobOf(video)).isEqualTo(newer.getFirst());
        assertThat(pictureOf(video)).isEqualTo(FIRST_JPEG);

        assertThat(transfer(video, newer.getFirst(), SECOND_JPEG)).isTrue();
        assertThat(transfer(video, older, FIRST_JPEG)).isFalse();
        assertThat(pictureOf(video)).isEqualTo(SECOND_JPEG);
    }

    /** Rule B, first case: the picture is first, so the new job is created after its commit. */
    @Test
    void aCreatorThatLocksTheVideoWaitsUntilThePictureIsCommitted() throws Exception {
        VideoId video = addVideo();
        JobId older = addJob(video);
        List<Future<Boolean>> waiting = new ArrayList<>();
        VideoThumbnailRepository steps = new StepsAroundSaving(() -> {
            waiting.add(otherThread.submit(() -> addJobUnderTheLockAndLookForAPicture(video)));
            untilSomeoneWaitsForALock();
        }, NOTHING);

        assertThat(service(clientWith(FIRST_JPEG), steps).transfer(state(video, older))).isTrue();

        assertThat(waiting.getFirst().get(PATIENCE_SECONDS, TimeUnit.SECONDS))
                .as("the picture was committed before the job was created").isTrue();
    }

    /** Rule B, second case: the creator is first, so the waiting transfer sees the new job and gives up. */
    @Test
    void aTransferThatWaitedForANewJobStoresNothing() throws Exception {
        VideoId video = addVideo();
        JobId older = addJob(video);
        CountDownLatch jobAdded = new CountDownLatch(1);
        List<Future<?>> creator = new ArrayList<>();
        AiServiceJobClient client = clientThat(() -> {
            creator.add(otherThread.submit(() -> transaction.executeWithoutResult(status -> {
                videos.findAndLock(video);
                addJob(video);
                jobAdded.countDown();
                untilSomeoneWaitsForALock();
            })));
            assertThat(jobAdded.await(PATIENCE_SECONDS, TimeUnit.SECONDS)).isTrue();
        }, FIRST_JPEG);

        assertThat(service(client, thumbnails).transfer(state(video, older))).isFalse();

        creator.getFirst().get(PATIENCE_SECONDS, TimeUnit.SECONDS);
        assertThat(numberOfPictures()).isZero();
    }

    // --- The repository

    @Test
    void aPictureCannotBeSavedWithoutATransaction() {
        VideoId video = addVideo();
        JobId job = addJob(video);

        assertThatThrownBy(() -> thumbnails.save(video, job, FIRST_JPEG))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(numberOfPictures()).isZero();
    }

    /** PostgreSQL counts how many blocks of the pictures it has read. */
    @Test
    void listingVideosAndTheirDetailsReadsNoPicture() {
        VideoId video = addVideo();
        transfer(video, addJob(video), largeJpeg());

        long before = blocksOfPicturesRead();
        catalog.list(new VideoPageRequest(0, VideoPageRequest.MAX_SIZE));
        catalog.details(video);
        thumbnails.findSourceJob(video);
        long afterListing = blocksOfPicturesRead();
        pictureOf(video);
        long afterReadingThePicture = blocksOfPicturesRead();

        assertThat(afterListing).isEqualTo(before);
        assertThat(afterReadingThePicture).as("the measurement notices a picture").isGreaterThan(afterListing);
    }

    /**
     * PostgreSQL quotes the refused row in the details of its error, and with it the beginning of the
     * picture. The driver would put them into the message of the exception.
     */
    @Test
    void aRefusedPictureIsQuotedNeitherInTheExceptionNorInALog(CapturedOutput output) throws Exception {
        VideoId video = addVideo();
        JobId job = addJob(video);
        byte[] secret = "PRIVATE-PICTURE-CONTENT".repeat(100).getBytes(StandardCharsets.US_ASCII);
        List<String> quotes = List.of("PRIVATE-PICTURE", HexFormat.of().formatHex(secret, 0, 16));

        String start = markTheDatabaseLog();
        Throwable failure = catchThrowable(() -> transfer(video, job, secret));
        String end = markTheDatabaseLog();

        assertThat(failure).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(quotes).noneMatch(messagesOf(failure)::contains);
        assertThat(quotes).noneMatch(LogEvents.of(output).text()::contains);
        String wholeLog = DatabaseLog.containing(postgres, end);
        String databaseLog = wholeLog.substring(wholeLog.indexOf(start));
        assertThat(databaseLog).as("PostgreSQL logged the error").contains("video_thumbnails_jpeg_check");
        assertThat(quotes).noneMatch(databaseLog::contains);
    }

    // --- Helpers

    private interface Step {
        void run() throws Exception;
    }

    private static void run(Step step) {
        try {
            step.run();
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new AssertionError("a step of the test failed", failure);
        }
    }

    /** The real repository, with something else happening just before and just after a picture is saved. */
    private final class StepsAroundSaving implements VideoThumbnailRepository {

        private final Step before;
        private final Step after;

        StepsAroundSaving(Step before, Step after) {
            this.before = before;
            this.after = after;
        }

        @Override
        public Optional<JobId> findSourceJob(VideoId videoId) {
            return thumbnails.findSourceJob(videoId);
        }

        @Override
        public void save(VideoId videoId, JobId sourceJob, byte[] jpeg) {
            run(before);
            thumbnails.save(videoId, sourceJob, jpeg);
            run(after);
        }

        @Override
        public void deleteForVideo(VideoId videoId) {
            thumbnails.deleteForVideo(videoId);
        }
    }

    private boolean transfer(VideoId video, JobId job, byte[] jpeg) {
        return service(clientWith(jpeg), thumbnails).transfer(state(video, job));
    }

    private VideoThumbnailService service(AiServiceJobClient client, VideoThumbnailRepository repository) {
        return new VideoThumbnailService(client, videos, jobs, repository, transactionManager);
    }

    private static AiServiceJobClient clientWith(byte[] jpeg) {
        return clientThat(NOTHING, jpeg);
    }

    private static AiServiceJobClient clientThat(Step whileDownloading, byte[] jpegOrNull) {
        return new AiServiceJobClient() {
            @Override
            public AiServiceJob findJob(JobId jobId, VideoId videoId) {
                throw new AssertionError("the state is already known");
            }

            @Override
            public Optional<byte[]> fetchThumbnail(JobId jobId) {
                run(whileDownloading);
                return Optional.ofNullable(jpegOrNull);
            }
        };
    }

    private static AiServiceJob state(VideoId video, JobId job) {
        return new AiServiceJob(job, video, AiServiceJobStatus.RUNNING, "evidence", 1000L, true, null);
    }

    private VideoId addVideo() {
        VideoId id = VideoId.newId();
        videos.add(Video.uploaded(id, new VideoTitle("Lecture"), VideoFormat.MP4, 1, NOW));
        return id;
    }

    /** All jobs have the same time, so only the order of the database can tell them apart. */
    private JobId addJob(VideoId video) {
        JobId id = JobId.newId();
        jobs.add(new IngestionJob(id, video, JobStatus.FAILED, 1, null, null, null, NOW, NOW));
        return id;
    }

    private boolean addJobUnderTheLockAndLookForAPicture(VideoId video) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            videos.findAndLock(video);
            boolean hasPicture = thumbnails.findSourceJob(video).isPresent();
            addJob(video);
            return hasPicture;
        }));
    }

    private JobId latestJobOf(VideoId video) {
        return jobs.findLatestForVideo(video).orElseThrow().id();
    }

    private byte[] pictureOf(VideoId video) {
        return jdbc.queryForObject("select jpeg from video_thumbnails where video_id = ?", byte[].class, video.value());
    }

    private int numberOfPictures() {
        return jdbc.queryForObject("select count(*) from video_thumbnails", Integer.class);
    }

    /**
     * Asks through a connection of its own: inside a transaction, PostgreSQL keeps showing the sessions as
     * they were when it was asked first.
     */
    private void untilSomeoneWaitsForALock() {
        JdbcTemplate observer = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS);
        while (observer.queryForObject(
                "select count(*) from pg_stat_activity where wait_event_type = 'Lock'", Integer.class) == 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("nobody waited for a lock");
            }
        }
    }

    /** Other tests write to the same log. The mark shows where the entries of this test begin and end. */
    private String markTheDatabaseLog() {
        String mark = "mark " + UUID.randomUUID();
        jdbc.execute("do $$ begin raise log '" + mark + "'; end $$");
        return mark;
    }

    /** PostgreSQL adds up what a connection has read only now and then, so it is told to do it now. */
    private long blocksOfPicturesRead() {
        jdbc.queryForList("select pg_stat_force_next_flush()");
        return jdbc.queryForObject("""
                select coalesce(toast_blks_read, 0) + coalesce(toast_blks_hit, 0)
                from pg_statio_user_tables where relname = 'video_thumbnails'
                """, Long.class);
    }

    private static String messagesOf(Throwable failure) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append('\n');
        }
        return messages.toString();
    }

    private static byte[] jpegWith(String text) {
        return asJpeg(("..." + text + "..").getBytes(StandardCharsets.US_ASCII));
    }

    /** Large enough that PostgreSQL stores it outside of the row, and not compressible. */
    private static byte[] largeJpeg() {
        byte[] content = new byte[50_000];
        new Random(1).nextBytes(content);
        return asJpeg(content);
    }

    private static byte[] asJpeg(byte[] content) {
        byte[] jpeg = content.clone();
        jpeg[0] = (byte) 0xFF;
        jpeg[1] = (byte) 0xD8;
        jpeg[2] = (byte) 0xFF;
        jpeg[jpeg.length - 2] = (byte) 0xFF;
        jpeg[jpeg.length - 1] = (byte) 0xD9;
        return jpeg;
    }
}
