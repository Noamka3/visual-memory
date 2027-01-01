package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.TestVideoContent.mp4;
import static dev.visualmemory.video.application.TestVideoContent.stream;
import static dev.visualmemory.video.application.TestVideoContent.webm;
import static dev.visualmemory.video.application.VideoUploadValidator.PREFIX_BYTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobStatus;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.application.TestVideoContent.TrackingStream;
import dev.visualmemory.video.application.TestVideoContent.TricklingStream;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoFilter;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoStatus;
import dev.visualmemory.video.domain.VideoTitle;
import dev.visualmemory.video.infrastructure.LocalVideoFileStorage;
import dev.visualmemory.video.infrastructure.TestVideoStorage;
import jakarta.persistence.EntityManagerFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.Resource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link UploadVideoService} against an isolated PostgreSQL (Testcontainers) and the real local
 * storage in a temporary directory.
 *
 * <p>Most tests build the service by hand from the real beans, wrapping one collaborator to
 * inject a failure or record what happens. The real Spring bean is tested too.
 *
 * <p>The pool name gives this class its own Spring context, so the connection pool it measures is
 * used by no other test class. Its short connection timeout turns a leaked transaction into a
 * quick failure rather than a hang (found by the deliberate-defect check).
 */
@SpringBootTest(properties = {
        "spring.datasource.hikari.pool-name=" + UploadVideoServiceIntegrationTest.POOL,
        // 2 s instead of Hikari's default of 30 s: a bug that leaves transactions open exhausts the
        // pool, and each later test then fails after 2 s instead of waiting 30 s.
        "spring.datasource.hikari.connection-timeout=2000"})
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UploadVideoServiceIntegrationTest {

    static final String POOL = "upload-video-service-test";

    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07.123456Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final long LIMIT = 1024L * 1024;
    private static final String TITLE = "Lecture";
    private static final String MP4 = "video/mp4";

    @Autowired
    private FolderRepository folders;

    @Autowired
    private VideoUploadValidator validator;

    @Autowired
    private VideoRepository videos;

    @Autowired
    private IngestionJobRepository jobs;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private UnattachedFiles notes;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @TempDir
    private Path root;

    private LocalVideoFileStorage storage;

    @BeforeEach
    void setUp() {
        storage = TestVideoStorage.in(root);
        emptyTables();
    }

    /** However an upload ended, it gave its database connection back to the pool. */
    @AfterEach
    void tearDown() throws SQLException {
        try {
            assertThat(dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections())
                    .as("connections still borrowed after the test")
                    .isZero();
        } finally {
            emptyTables();
        }
    }

    private void emptyTables() {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
        jdbc.update("delete from unattached_files");
    }

    @Nested
    class Success {

        @Test
        void storesTheWholeFileAndCommitsTheVideoAndItsJob() throws IOException {
            byte[] content = mp4(5 * PREFIX_BYTES + 321);
            TrackingStream callerStream = new TrackingStream(content);

            UploadedVideo result = service().upload(TITLE, MP4, callerStream, null);

            assertThat(result.status()).isEqualTo(VideoStatus.UPLOADED);
            StorageKey key = StorageKey.forVideo(result.videoId(), VideoFormat.MP4);
            assertThat(Files.readAllBytes(root.resolve(key.value()))).isEqualTo(content);
            assertThat(videos.findById(result.videoId())).contains(
                    Video.uploaded(result.videoId(), new VideoTitle(TITLE),
                            VideoFormat.MP4, content.length, NOW));
            assertThat(jobs.findLatestForVideo(result.videoId())).contains(
                    IngestionJob.pendingFor(result.jobId(), result.videoId(), NOW));
            assertThat(notedFiles()).as("the file belongs to a video now").isEmpty();
            assertThat(callerStream.closed).as("the caller owns its stream").isFalse();
        }

        @Test
        void savesTheSizeActuallyStoredFromASlowStream() throws IOException {
            byte[] content = webm(3 * PREFIX_BYTES + 7);

            UploadedVideo result = service().upload(TITLE, "video/webm", new TricklingStream(content, 5), null);

            assertThat(videos.findById(result.videoId())).map(Video::sizeBytes).contains((long) content.length);
            Path file = root.resolve(StorageKey.forVideo(result.videoId(), VideoFormat.WEBM).value());
            assertThat(Files.readAllBytes(file)).isEqualTo(content);
        }

        @Test
        void acceptsAFileOfExactlyTheLimit() {
            UploadedVideo result = service().upload(TITLE, MP4, stream(mp4((int) LIMIT)), null);

            assertThat(videos.findById(result.videoId())).map(Video::sizeBytes).contains(LIMIT);
        }

        @Test
        void concurrentUploadsAreStoredAndSavedSeparately() throws Exception {
            UploadVideoService service = service();
            int uploads = 8;
            List<byte[]> contents = new ArrayList<>();
            List<Callable<UploadedVideo>> tasks = new ArrayList<>();
            for (int i = 0; i < uploads; i++) {
                byte[] content = mp4(PREFIX_BYTES + 1000 * i + 1);
                contents.add(content);
                tasks.add(() -> service.upload("Video " + content.length, MP4, new TricklingStream(content, 512), null));
            }

            List<UploadedVideo> results = new ArrayList<>();
            try (ExecutorService executor = Executors.newFixedThreadPool(uploads)) {
                for (Future<UploadedVideo> future : executor.invokeAll(tasks)) {
                    results.add(future.get());
                }
            }

            assertThat(results).extracting(UploadedVideo::videoId).doesNotHaveDuplicates();
            assertThat(videos.count(VideoFilter.all())).isEqualTo(uploads);
            for (int i = 0; i < uploads; i++) {
                UploadedVideo result = results.get(i);
                byte[] content = contents.get(i);
                Path file = root.resolve(StorageKey.forVideo(result.videoId(), VideoFormat.MP4).value());
                assertThat(Files.readAllBytes(file)).isEqualTo(content);
                assertThat(videos.findById(result.videoId())).map(Video::sizeBytes).contains((long) content.length);
                assertThat(jobs.findLatestForVideo(result.videoId())).map(IngestionJob::id).contains(result.jobId());
            }
        }
    }

    /** The real bean, as Spring wires it: its storage, repositories, transactions and clock. */
    @Nested
    class SpringBean {

        @Autowired
        private UploadVideoService uploadVideoService;

        @Autowired
        private VideoFileStorage contextStorage;

        @Test
        void uploadsThroughTheWiredCollaborators() throws IOException {
            byte[] content = mp4(2 * PREFIX_BYTES);
            Instant before = Instant.now();

            UploadedVideo result = uploadVideoService.upload(TITLE, MP4, stream(content), null);

            // The context's storage is a per-run temporary directory (test application.properties).
            StorageKey key = StorageKey.forVideo(result.videoId(), VideoFormat.MP4);
            try (InputStream stored = contextStorage.open(key).getInputStream()) {
                assertThat(stored.readAllBytes()).isEqualTo(content);
                Video saved = videos.findById(result.videoId()).orElseThrow();
                assertThat(saved.createdAt()).isBetween(before.minusSeconds(1), Instant.now());
                assertThat(saved.createdAt().getNano() % 1000).as("read back in whole microseconds").isZero();
                assertThat(jobs.findLatestForVideo(result.videoId())).map(IngestionJob::status)
                        .contains(JobStatus.PENDING);
            } finally {
                contextStorage.delete(key);
            }
        }
    }

    @Nested
    class Transactions {

        @Test
        void writesTheFileWithoutATransactionOrADatabaseConnection() throws SQLException {
            HikariDataSource pool = dataSource.unwrap(HikariDataSource.class);
            assertThat(pool.getPoolName()).isEqualTo(POOL);
            List<TransactionSnapshot> duringStore = new ArrayList<>();
            List<TransactionSnapshot> duringAdd = new ArrayList<>();
            VideoFileStorage recordingStorage = new ForwardingStorage(storage) {
                @Override
                public long store(StorageKey key, InputStream content, long maxBytes) {
                    duringStore.add(TransactionSnapshot.take(pool, entityManagerFactory));
                    return super.store(key, content, maxBytes);
                }
            };
            VideoRepository recordingVideos = new ForwardingVideos(videos) {
                @Override
                public void add(Video video) {
                    duringAdd.add(TransactionSnapshot.take(pool, entityManagerFactory));
                    super.add(video);
                }
            };
            IngestionJobRepository recordingJobs = jobsAdding(job -> {
                duringAdd.add(TransactionSnapshot.take(pool, entityManagerFactory));
                jobs.add(job);
            });

            service(recordingStorage, recordingVideos, recordingJobs, transactionManager, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null);

            assertThat(duringStore).containsExactly(TransactionSnapshot.NONE);
            assertThat(duringAdd).hasSize(2);
            TransactionSnapshot videoInsert = duringAdd.get(0);
            assertThat(videoInsert.transactionActive()).isTrue();
            assertThat(videoInsert.entityManager()).as("an entity manager is bound to the transaction").isNotNull();
            assertThat(videoInsert.activeConnections()).as("the measurement sees the connection in use").isPositive();
            assertThat(duringAdd.get(1)).as("both rows are written in the same transaction").isEqualTo(videoInsert);
        }

        @Test
        void refusesToRunInsideAnExistingTransactionBeforeReadingAnything() {
            RecordingStorage recordingStorage = new RecordingStorage(storage);
            TrackingStream content = new TrackingStream(mp4(PREFIX_BYTES));
            UploadVideoService service = service(recordingStorage, videos, jobs, transactionManager, FIXED_CLOCK);

            assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> service.upload(TITLE, MP4, content, null)))
                    .isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessage("upload must not run inside an existing transaction");

            assertThat(content.bytesRead).isZero();
            assertThat(recordingStorage.storedKeys).isEmpty();
            assertNothingSaved();
        }

        @Test
        void aRollbackOnlyMarkFromAJoinedTransactionIsNeverReportedAsSuccess() {
            // A participant marks the shared transaction rollback-only without throwing ("global" mark).
            IngestionJobRepository markingJobs = jobsAdding(job -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        jobs.add(job);
                        status.setRollbackOnly();
                    }));
            RecordingStorage recordingStorage = new RecordingStorage(storage);

            assertThatThrownBy(() -> service(recordingStorage, videos, markingJobs, transactionManager, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(UnexpectedRollbackException.class)
                    .hasMessage("upload transaction was marked rollback-only");

            assertNothingSaved();
            assertThat(recordingStorage.deletedKeys).containsExactlyElementsOf(recordingStorage.storedKeys);
            assertNoVideoFiles();
        }

        @Test
        void aLocalRollbackOnlyMarkIsNeverReportedAsSuccess() {
            // Spring's commit of a locally marked transaction rolls back without throwing.
            List<String> calls = new ArrayList<>();
            PlatformTransactionManager markingManager = new ForwardingTransactionManager(transactionManager) {
                @Override
                public TransactionStatus getTransaction(TransactionDefinition definition) {
                    TransactionStatus status = super.getTransaction(definition);
                    status.setRollbackOnly();
                    return status;
                }

                @Override
                public void commit(TransactionStatus status) {
                    calls.add("commit");
                    super.commit(status);
                }

                @Override
                public void rollback(TransactionStatus status) {
                    calls.add("rollback");
                    super.rollback(status);
                }
            };

            assertThatThrownBy(() -> service(storage, videos, jobs, markingManager, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(UnexpectedRollbackException.class)
                    .hasMessage("upload transaction was marked rollback-only");

            assertThat(calls).containsExactly("rollback");
            assertNothingSaved();
            assertNoVideoFiles();
        }
    }

    /** Failures before the commit is attempted: nothing was committed, so the file is deleted. */
    @Nested
    class FailuresBeforeTheCommit {

        @Test
        void aRejectedUploadStoresAndSavesNothing() {
            RecordingStorage recordingStorage = new RecordingStorage(storage);

            assertThatThrownBy(() -> service(recordingStorage, videos, jobs, transactionManager, FIXED_CLOCK)
                    .upload(" ", MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isInstanceOf(VideoUploadRejectedException.class);

            assertThat(recordingStorage.storedKeys).isEmpty();
            assertNothingSaved();
        }

        @Test
        void aFileOverTheLimitIsNeitherStoredNorSaved() {
            assertThatThrownBy(() -> service().upload(TITLE, MP4, stream(mp4((int) LIMIT + 1)), null))
                    .isExactlyInstanceOf(VideoFileTooLargeException.class);

            assertNothingSaved();
            assertNoVideoFiles();
        }

        @Test
        void aStorageFailureSavesNothingAndLeavesNothing() {
            RecordingStorage failingStorage = new RecordingStorage(storage) {
                @Override
                public long store(StorageKey key, InputStream content, long maxBytes) {
                    throw new VideoStorageException("simulated storage failure");
                }
            };

            assertThatThrownBy(() -> service(failingStorage, videos, jobs, transactionManager, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(VideoStorageException.class);

            // The storage may have failed after it had stored the file, so the file is deleted in any case.
            assertThat(failingStorage.deletedKeys).hasSize(1);
            assertNothingSaved();
            assertNoVideoFiles();
        }

        @Test
        void anExistingFileUnderTheKeyIsNeitherOverwrittenNorDeleted() throws IOException {
            byte[] existing = "another upload's file".getBytes(StandardCharsets.UTF_8);
            RecordingStorage preoccupiedStorage = new RecordingStorage(storage) {
                @Override
                public long store(StorageKey key, InputStream content, long maxBytes) {
                    storage.store(key, new ByteArrayInputStream(existing), maxBytes);
                    return super.store(key, content, maxBytes);
                }
            };

            assertThatThrownBy(() -> service(preoccupiedStorage, videos, jobs, transactionManager, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isInstanceOf(VideoStorageException.class);

            assertThat(preoccupiedStorage.deletedKeys).isEmpty();
            assertThat(Files.readAllBytes(onlyVideoFile())).isEqualTo(existing);
            assertNothingSaved();
            assertThat(notedFiles()).isEmpty();
        }

        @Test
        void aClockFailureAfterTheFileWasStoredDeletesTheFile() {
            Clock failingClock = new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    throw new IllegalStateException("simulated clock failure");
                }
            };

            assertThatThrownBy(() -> service(storage, videos, jobs, transactionManager, failingClock)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .hasMessage("simulated clock failure");

            assertNothingSaved();
            assertNoVideoFiles();
        }

        @Test
        void failingToBeginTheTransactionDeletesTheFile() {
            PlatformTransactionManager unavailable = new ForwardingTransactionManager(transactionManager) {
                @Override
                public TransactionStatus getTransaction(TransactionDefinition definition) {
                    throw new CannotCreateTransactionException("simulated: no connection");
                }
            };

            assertThatThrownBy(() -> service(storage, videos, jobs, unavailable, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(CannotCreateTransactionException.class);

            assertNothingSaved();
            assertNoVideoFiles();
        }

        @Test
        void aFailedVideoInsertSavesNothingAndDeletesTheFile() {
            VideoRepository failingVideos = new ForwardingVideos(videos) {
                @Override
                public void add(Video video) {
                    throw new DataIntegrityViolationException("simulated video insert failure");
                }
            };

            assertThatThrownBy(() -> service(storage, failingVideos, jobs, transactionManager, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(DataIntegrityViolationException.class);

            assertNothingSaved();
            assertNoVideoFiles();
        }

        @Test
        void aFailedJobInsertRollsBackTheVideoTooAndDeletesTheFile() {
            // The job row is really inserted (and flushed) before the failure.
            IngestionJobRepository failingJobs = jobsAdding(job -> {
                jobs.add(job);
                throw new DataIntegrityViolationException("simulated job failure");
            });

            assertThatThrownBy(() -> service(storage, videos, failingJobs, transactionManager, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(DataIntegrityViolationException.class);

            assertNothingSaved();
            assertNoVideoFiles();
        }

        @Test
        void aFailedRollbackKeepsTheFileAndTheOriginalFailure() {
            IngestionJobRepository failingJobs = jobsAdding(job -> {
                throw new DataIntegrityViolationException("simulated job failure");
            });
            TransactionSystemException rollbackFailure = new TransactionSystemException("simulated rollback failure");
            PlatformTransactionManager failingRollback = new ForwardingTransactionManager(transactionManager) {
                @Override
                public void rollback(TransactionStatus status) {
                    super.rollback(status);
                    throw rollbackFailure;
                }
            };

            assertThatThrownBy(() -> service(storage, videos, failingJobs, failingRollback, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(DataIntegrityViolationException.class)
                    .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(rollbackFailure));

            assertNothingSaved();
            assertThat(videoFiles()).as("not proven uncommitted, so kept").hasSize(1);
            assertThat(notedFiles().values()).as("the next start decides").containsExactly("UPLOADING");
        }

        @Test
        void aFailedDeleteKeepsTheOriginalFailureAndAddsTheDeleteFailure() {
            IngestionJobRepository failingJobs = jobsAdding(job -> {
                throw new DataIntegrityViolationException("simulated job failure");
            });
            VideoStorageException deleteFailure = new VideoStorageException("simulated delete failure");
            VideoFileStorage undeletableStorage = new ForwardingStorage(storage) {
                @Override
                public void delete(StorageKey key) {
                    throw deleteFailure;
                }
            };

            assertThatThrownBy(() -> service(undeletableStorage, videos, failingJobs, transactionManager, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(DataIntegrityViolationException.class)
                    .hasMessage("simulated job failure")
                    .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(deleteFailure));

            assertNothingSaved();
            assertThat(videoFiles()).as("the orphan file stays").hasSize(1);
            assertThat(notedFiles().values()).as("the next start deletes it").containsExactly("TO_DELETE");
        }
    }

    /** Once the commit has started, its outcome is unknown whatever the exception: the file is kept. */
    @Nested
    class FailuresDuringTheCommit {

        static Stream<RuntimeException> commitFailures() {
            return Stream.of(
                    new TransactionSystemException("simulated: reply lost"),
                    new UnexpectedRollbackException("simulated: thrown although committed"),
                    new IllegalStateException("simulated: after-commit callback failed"));
        }

        @ParameterizedTest
        @MethodSource("commitFailures")
        void aFailureAfterASuccessfulCommitKeepsTheFileAndReportsAnUnknownOutcome(RuntimeException failure) {
            PlatformTransactionManager committingThenFailing = new ForwardingTransactionManager(transactionManager) {
                @Override
                public void commit(TransactionStatus status) {
                    super.commit(status);
                    throw failure;
                }
            };

            assertThatThrownBy(() -> service(storage, videos, jobs, committingThenFailing, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(VideoUploadOutcomeUnknownException.class)
                    .hasMessage("the outcome of the upload is unknown")
                    .hasCause(failure)
                    .isInstanceOfSatisfying(VideoUploadOutcomeUnknownException.class, unknown -> {
                        VideoId videoId = unknown.videoId();
                        assertThat(videos.findById(videoId)).as("the rows were committed").isPresent();
                        assertThat(jobs.findLatestForVideo(videoId)).isPresent();
                        Path file = root.resolve(StorageKey.forVideo(videoId, VideoFormat.MP4).value());
                        assertThat(file).as("the committed row's file is kept").isRegularFile();
                        assertThat(notedFiles()).as("the next start does not touch it").isEmpty();
                    });
        }

        @Test
        void anUnexpectedRollbackDuringTheCommitStillKeepsTheFile() {
            // The exception type alone is not trusted as proof of a rollback (the next start deletes the file).
            PlatformTransactionManager rollingBack = new ForwardingTransactionManager(transactionManager) {
                @Override
                public void commit(TransactionStatus status) {
                    super.rollback(status);
                    throw new UnexpectedRollbackException("simulated rollback during commit");
                }
            };

            assertThatThrownBy(() -> service(storage, videos, jobs, rollingBack, FIXED_CLOCK)
                    .upload(TITLE, MP4, stream(mp4(PREFIX_BYTES)), null))
                    .isExactlyInstanceOf(VideoUploadOutcomeUnknownException.class);

            assertNothingSaved();
            assertThat(videoFiles()).as("kept for now").hasSize(1);
            assertThat(notedFiles().values()).as("the next start decides").containsExactly("UPLOADING");
        }
    }

    /**
     * What the current thread holds at one moment: whether a transaction and transaction
     * synchronization are active, the resource JPA bound for the entity manager factory (if any),
     * the number of bound transaction resources, and the pool's connections in use.
     */
    private record TransactionSnapshot(boolean transactionActive, boolean synchronizationActive,
            Object entityManager, int boundResources, int activeConnections) {

        static final TransactionSnapshot NONE = new TransactionSnapshot(false, false, null, 0, 0);

        static TransactionSnapshot take(HikariDataSource pool, EntityManagerFactory entityManagerFactory) {
            return new TransactionSnapshot(
                    TransactionSynchronizationManager.isActualTransactionActive(),
                    TransactionSynchronizationManager.isSynchronizationActive(),
                    TransactionSynchronizationManager.getResource(entityManagerFactory),
                    TransactionSynchronizationManager.getResourceMap().size(),
                    pool.getHikariPoolMXBean().getActiveConnections());
        }
    }

    private UploadVideoService service() {
        return service(storage, videos, jobs, transactionManager, FIXED_CLOCK);
    }

    private UploadVideoService service(VideoFileStorage fileStorage, VideoRepository videoRepository,
            IngestionJobRepository jobRepository, PlatformTransactionManager manager, Clock clock) {
        VideoFiles files = new VideoFiles(fileStorage, notes);
        return new UploadVideoService(validator, files, videoRepository, jobRepository, folders, manager, clock, LIMIT);
    }

    /** The real job repository, with {@code add} replaced. */
    private IngestionJobRepository jobsAdding(Consumer<IngestionJob> add) {
        return new IngestionJobRepository() {
            @Override
            public void add(IngestionJob job) {
                add.accept(job);
            }

            @Override
            public Optional<IngestionJob> findLatestForVideo(VideoId videoId) {
                return jobs.findLatestForVideo(videoId);
            }

            @Override
            public void deleteAllForVideo(VideoId videoId) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private void assertNothingSaved() {
        assertThat(jdbc.queryForObject("select count(*) from videos", Long.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ingestion_jobs", Long.class)).isZero();
    }

    private void assertNoVideoFiles() {
        assertThat(videoFiles()).isEmpty();
        assertThat(notedFiles()).as("nothing is left to do").isEmpty();
    }

    /** The state of the note about each file, by the file's name. */
    private Map<String, String> notedFiles() {
        Map<String, String> states = new HashMap<>();
        jdbc.query("select storage_key, state from unattached_files", row -> {
            states.put(row.getString("storage_key"), row.getString("state"));
        });
        return states;
    }

    private Path onlyVideoFile() {
        List<Path> files = videoFiles();
        assertThat(files).hasSize(1);
        return files.getFirst();
    }

    private List<Path> videoFiles() {
        Path videosDirectory = root.resolve("videos");
        if (!Files.exists(videosDirectory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(videosDirectory)) {
            return files.toList();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static class ForwardingStorage implements VideoFileStorage {

        private final VideoFileStorage delegate;

        ForwardingStorage(VideoFileStorage delegate) {
            this.delegate = delegate;
        }

        @Override
        public long store(StorageKey key, InputStream content, long maxBytes) {
            return delegate.store(key, content, maxBytes);
        }

        @Override
        public Resource open(StorageKey key) {
            return delegate.open(key);
        }

        @Override
        public void delete(StorageKey key) {
            delegate.delete(key);
        }
    }

    /** Records the keys of successful stores and of every delete call. */
    private static class RecordingStorage extends ForwardingStorage {

        final List<StorageKey> storedKeys = new ArrayList<>();
        final List<StorageKey> deletedKeys = new ArrayList<>();

        RecordingStorage(VideoFileStorage delegate) {
            super(delegate);
        }

        @Override
        public long store(StorageKey key, InputStream content, long maxBytes) {
            long size = super.store(key, content, maxBytes);
            storedKeys.add(key);
            return size;
        }

        @Override
        public void delete(StorageKey key) {
            deletedKeys.add(key);
            super.delete(key);
        }
    }

    private static class ForwardingVideos implements VideoRepository {

        private final VideoRepository delegate;

        ForwardingVideos(VideoRepository delegate) {
            this.delegate = delegate;
        }

        @Override
        public void add(Video video) {
            delegate.add(video);
        }

        @Override
        public Optional<Video> findById(VideoId id) {
            return delegate.findById(id);
        }

        @Override
        public List<Video> findNewestFirst(VideoFilter filter, int offset, int limit) {
            return delegate.findNewestFirst(filter, offset, limit);
        }

        @Override
        public long count(VideoFilter filter) {
            return delegate.count(filter);
        }

        @Override
        public boolean rename(VideoId id, VideoTitle title) {
            return delegate.rename(id, title);
        }

        @Override
        public boolean moveTo(VideoId id, FolderId folderId) {
            return delegate.moveTo(id, folderId);
        }

        @Override
        public Optional<Video> findAndLock(VideoId id) {
            return delegate.findAndLock(id);
        }

        @Override
        public void delete(VideoId id) {
            delegate.delete(id);
        }
    }

    private static class ForwardingTransactionManager implements PlatformTransactionManager {

        private final PlatformTransactionManager delegate;

        ForwardingTransactionManager(PlatformTransactionManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return delegate.getTransaction(definition);
        }

        @Override
        public void commit(TransactionStatus status) {
            delegate.commit(status);
        }

        @Override
        public void rollback(TransactionStatus status) {
            delegate.rollback(status);
        }
    }
}
