package dev.visualmemory.video.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.zaxxer.hikari.HikariDataSource;
import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.shared.api.DatabaseFailures;
import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoFilter;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link VideoCatalogService} against an isolated PostgreSQL (Testcontainers): that its
 * transaction really is read-only and {@code REPEATABLE READ} in the database, that both queries
 * of a call see one snapshot, that the pooled connection goes back clean after success and
 * failure, and how many statements a call sends.
 *
 * <p>The pool is shrunk to exactly one connection before each test (startup needs two, for
 * Flyway), and has its own name, so its own Spring context. Whatever a call leaves on its
 * connection is therefore seen by the next statement, and a leaked transaction makes the next
 * call fail within the short connection timeout instead of hanging.
 * Changes "from another client" go through {@link #outside}, a separate connection that is not
 * from the pool.
 */
@SpringBootTest(properties = {
        "spring.datasource.hikari.pool-name=" + VideoCatalogServiceIntegrationTest.POOL,
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.minimum-idle=1",
        "spring.datasource.hikari.connection-timeout=1000",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=WARN"})
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class VideoCatalogServiceIntegrationTest {

    static final String POOL = "video-catalog-service-test";
    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07.123456Z");
    private static final String SETTINGS =
            "select current_setting('transaction_isolation'), current_setting('transaction_read_only'), pg_backend_pid()";

    @Autowired
    private VideoCatalogService service;

    @Autowired
    private VideoRepository videos;

    @Autowired
    private IngestionJobRepository jobs;

    @Autowired
    private VideoFileStorage storage;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JdbcConnectionDetails connectionDetails;

    private JdbcTemplate outside;

    @BeforeEach
    void setUp() {
        outside = new JdbcTemplate(new DriverManagerDataSource(
                connectionDetails.getJdbcUrl(), connectionDetails.getUsername(), connectionDetails.getPassword()));
        useASingleConnection();
        emptyTables();
    }

    @AfterEach
    void emptyTables() {
        outside.update("delete from ingestion_jobs");
        outside.update("delete from videos");
    }

    @Nested
    class TransactionSettings {

        @Test
        void aListRunsReadOnlyAndRepeatableReadInTheDatabase() {
            ProbingVideos probe = new ProbingVideos();

            new VideoCatalogService(probe, jobs, transactionManager).list(new VideoPageRequest(0, 20));

            assertThat(probe.settings).hasSize(2).allSatisfy(VideoCatalogServiceIntegrationTest::assertSnapshotRead);
            assertThat(probe.backends()).as("both queries on one connection").hasSize(1);
        }

        @Test
        void aDetailsRequestRunsReadOnlyAndRepeatableReadInTheDatabase() {
            Video video = saved("Lecture", NOW);
            ProbingVideos probe = new ProbingVideos();

            new VideoCatalogService(probe, jobs, transactionManager).details(video.id());

            assertThat(probe.settings).hasSize(1).allSatisfy(VideoCatalogServiceIntegrationTest::assertSnapshotRead);
        }

        @Test
        void theDatabaseRefusesAWriteInsideTheTransaction() {
            VideoRepository writing = new ForwardingVideos(videos) {
                @Override
                public List<Video> findNewestFirst(VideoFilter filter, int offset, int limit) {
                    entityManager.createNativeQuery("delete from videos").executeUpdate();
                    return super.findNewestFirst(filter, offset, limit);
                }
            };
            saved("kept", NOW);

            Throwable failure = catchThrowable(
                    () -> new VideoCatalogService(writing, jobs, transactionManager).list(new VideoPageRequest(0, 20)));

            assertThat(sqlStateOf(failure)).as("read_only_sql_transaction").isEqualTo("25006");
            assertThat(DatabaseFailures.isUnavailable(failure)).isFalse();
            assertThat(outside.queryForObject("select count(*) from videos", Long.class)).isEqualTo(1);
        }

        @Test
        void refusesToJoinAnExistingTransaction() {
            Throwable failure = catchThrowable(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> service.list(new VideoPageRequest(0, 20))));

            assertThat(failure).isInstanceOf(IllegalStateException.class);
            assertConnectionReturnedClean();
        }
    }

    /** A change committed by another client between the two queries of one call is not seen by the second. */
    @Nested
    class Snapshot {

        @Test
        void theTotalIsCountedFromTheSameSnapshotAsThePage() {
            saved("first", NOW);
            saved("second", NOW.plusSeconds(1));
            VideoRepository uploadsBetweenQueries = new ForwardingVideos(videos) {
                @Override
                public List<Video> findNewestFirst(VideoFilter filter, int offset, int limit) {
                    List<Video> page = super.findNewestFirst(filter, offset, limit);
                    insertVideo(UUID.randomUUID(), NOW.plusSeconds(2));
                    return page;
                }
            };

            VideoPage page = new VideoCatalogService(uploadsBetweenQueries, jobs, transactionManager)
                    .list(new VideoPageRequest(0, 20));

            assertThat(page.items()).hasSize(2);
            assertThat(page.totalItems()).as("the video committed after the page was read is not counted").isEqualTo(2);
            VideoPage next = service.list(new VideoPageRequest(0, 20));
            assertThat(next.totalItems()).as("a later call sees it").isEqualTo(3);
            assertThat(next.items()).hasSize(3);
        }

        @Test
        void theLatestJobIsFromTheSameSnapshotAsTheVideo() {
            Video video = saved("Lecture", NOW);
            IngestionJob first = IngestionJob.pendingFor(JobId.newId(), video.id(), NOW);
            jobs.add(first);
            UUID newer = UUID.randomUUID();
            IngestionJobRepository newJobBetweenQueries = new IngestionJobRepository() {
                @Override
                public void add(IngestionJob job) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Optional<IngestionJob> findLatestForVideo(VideoId videoId) {
                    insertJob(newer, videoId.value(), NOW.plusSeconds(5));
                    outside.update("update videos set status = 'PROCESSING' where id = ?", videoId.value());
                    return jobs.findLatestForVideo(videoId);
                }

                @Override
                public void deleteAllForVideo(VideoId videoId) {
                    throw new UnsupportedOperationException();
                }
            };

            VideoDetails details = new VideoCatalogService(videos, newJobBetweenQueries, transactionManager)
                    .details(video.id());

            assertThat(details.video()).isEqualTo(video);
            assertThat(details.job()).as("the job committed after the video was read is not seen").contains(first);
            VideoDetails later = service.details(video.id());
            assertThat(later.job()).map(job -> job.id().value()).contains(newer);
            assertThat(later.video().status().name()).isEqualTo("PROCESSING");
        }
    }

    @Nested
    class ConnectionCleanup {

        @Test
        void afterASuccessfulListTheConnectionIsBackWithItsDefaultSettings() {
            saved("Lecture", NOW);
            ProbingVideos probe = new ProbingVideos();

            new VideoCatalogService(probe, jobs, transactionManager).list(new VideoPageRequest(0, 20));

            assertConnectionReturnedClean();
            assertThat(backendPid()).as("the same physical connection is reused").isEqualTo(probe.backends().get(0));
            assertAWriteStillWorks();
        }

        @Test
        void afterDetailsAndAfterAMissingVideoTheConnectionIsBackClean() {
            Video video = saved("Lecture", NOW);

            service.details(video.id());
            assertConnectionReturnedClean();

            assertThat(catchThrowable(() -> service.details(VideoId.newId()))).isInstanceOf(VideoNotFoundException.class);
            assertConnectionReturnedClean();
            assertAWriteStillWorks();
        }

        @Test
        void afterAFailingQueryTheConnectionIsBackClean() {
            RuntimeException boom = new IllegalStateException("boom");
            ProbingVideos failing = new ProbingVideos() {
                @Override
                public long count(VideoFilter filter) {
                    throw boom;
                }
            };

            Throwable failure = catchThrowable(
                    () -> new VideoCatalogService(failing, jobs, transactionManager).list(new VideoPageRequest(0, 20)));

            assertThat(failure).isSameAs(boom);
            assertConnectionReturnedClean();
            assertThat(backendPid()).isEqualTo(failing.backends().get(0));
            assertAWriteStillWorks();
            assertThat(service.list(new VideoPageRequest(0, 20)).totalItems()).isEqualTo(1);
        }
    }

    @Nested
    class Failures {

        @Test
        void noFreeConnectionMeansTheDatabaseIsUnavailable() throws SQLException {
            Throwable failure;
            try (Connection held = dataSource.getConnection()) {
                failure = catchThrowable(() -> service.list(new VideoPageRequest(0, 20)));
            }

            assertThat(failure).isInstanceOf(CannotCreateTransactionException.class);
            assertThat(DatabaseFailures.isUnavailable(failure)).isTrue();
            assertThat(service.list(new VideoPageRequest(0, 20)).totalItems()).isZero();
            assertConnectionReturnedClean();
        }

        @Test
        void aConnectionLostBetweenTheQueriesIsUnavailableAndThePoolRecovers(CapturedOutput output) {
            saved("Lecture", NOW);
            VideoRepository killedAfterThePage = new ForwardingVideos(videos) {
                @Override
                public List<Video> findNewestFirst(VideoFilter filter, int offset, int limit) {
                    Object backend = entityManager.createNativeQuery("select pg_backend_pid()").getSingleResult();
                    List<Video> page = super.findNewestFirst(filter, offset, limit);
                    outside.queryForObject("select pg_terminate_backend(?)", Boolean.class, backend);
                    return page;
                }
            };

            Throwable failure = catchThrowable(() -> new VideoCatalogService(killedAfterThePage, jobs, transactionManager)
                    .list(new VideoPageRequest(0, 20)));

            assertThat(failure).as("the count ran on a dead connection").isInstanceOf(DataAccessException.class);
            assertThat(sqlStateOf(failure)).as("the count query's own failure (57P01 admin_shutdown, or a class 08"
                    + " connection error), not a later rollback failure, which carries no SQLSTATE")
                    .matches("57P\\d\\d|08\\w{3}");
            assertThat(DatabaseFailures.isUnavailable(failure)).isTrue();
            assertThat(DatabaseFailures.sqlState(failure)).isPresent();
            assertThat(LogEvents.of(output).text()).as("Hibernate does not log the database's message; the pool still reports"
                    + " the broken connection itself, which only happens for connection-level errors")
                    .doesNotContain("org.hibernate.orm.jdbc.error").doesNotContain("HHH000247");
            assertThat(pool().getHikariPoolMXBean().getActiveConnections()).isZero();
            assertThat(service.list(new VideoPageRequest(0, 20)).totalItems()).as("a new connection replaces it").isEqualTo(1);
            assertConnectionReturnedClean();
        }

        /**
         * Seen on Linux as a 500 for a stopped database. Two things hid the lookup's failure:
         * Hibernate's {@code find} swallowed it and returned "not found", and the rollback on the
         * dead connection then failed with "connection is closed", which has no SQLSTATE.
         */
        @Test
        void aConnectionLostDuringTheContentLookupIsUnavailableToo(CapturedOutput output) {
            Video video = saved("Lecture", NOW);
            VideoRepository killedBeforeTheLookup = new ForwardingVideos(videos) {
                @Override
                public Optional<Video> findById(VideoId id) {
                    Object backend = entityManager.createNativeQuery("select pg_backend_pid()").getSingleResult();
                    outside.queryForObject("select pg_terminate_backend(?)", Boolean.class, backend);
                    return super.findById(id);
                }
            };

            Throwable failure = catchThrowable(
                    () -> new VideoContentService(killedBeforeTheLookup, storage, transactionManager).locate(video.id()));

            assertThat(failure).isInstanceOf(DataAccessException.class);
            assertThat(sqlStateOf(failure)).matches("57P\\d\\d|08\\w{3}");
            assertThat(DatabaseFailures.isUnavailable(failure)).isTrue();
            assertThat(LogEvents.of(output).text()).as("Hibernate's own error line would quote the driver's message and the SQL")
                    .doesNotContain("HHH90010102").doesNotContain("org.hibernate.orm.session");
            assertThat(pool().getHikariPoolMXBean().getActiveConnections()).isZero();
            assertConnectionReturnedClean();

            Throwable fromDetails = catchThrowable(
                    () -> new VideoCatalogService(killedBeforeTheLookup, jobs, transactionManager).details(video.id()));
            assertThat(DatabaseFailures.isUnavailable(fromDetails)).as("the details endpoint uses the same lookup").isTrue();
        }

        @Test
        void aStoredRowThatBreaksADomainRuleIsAFailureOfTheRequestNotAnOutage() {
            UUID id = UUID.randomUUID();
            // The database accepts any well-formed key; Video requires the key derived from its own id.
            String anotherVideosKey = "videos/" + UUID.randomUUID() + ".mp4";
            insertVideo(id, anotherVideosKey, NOW);

            Throwable fromList = catchThrowable(() -> service.list(new VideoPageRequest(0, 20)));
            Throwable fromDetails = catchThrowable(() -> service.details(new VideoId(id)));

            assertThat(fromList).isInstanceOf(DataAccessException.class);
            assertThat(fromDetails).isInstanceOf(DataAccessException.class);
            assertThat(DatabaseFailures.isUnavailable(fromList)).isFalse();
            assertThat(DatabaseFailures.isUnavailable(fromDetails)).isFalse();
            assertConnectionReturnedClean();
        }
    }

    /** Statements prepared by one call of the real bean, from Hibernate's statistics. */
    @Nested
    class StatementCounts {

        @Test
        void aListSendsTwoStatementsWhateverThePageHolds() {
            assertThat(statementsOf(() -> service.list(new VideoPageRequest(0, 20)))).as("empty catalog").isEqualTo(2);

            for (int i = 0; i < 100; i++) {
                Video video = saved("video " + i, NOW.plusSeconds(i));
                jobs.add(IngestionJob.pendingFor(JobId.newId(), video.id(), NOW));
            }

            assertThat(statementsOf(() -> service.list(new VideoPageRequest(0, 1)))).isEqualTo(2);
            assertThat(statementsOf(() -> assertThat(service.list(new VideoPageRequest(0, 100)).items()).hasSize(100)))
                    .as("100 videos with jobs: no statement per video").isEqualTo(2);
            assertThat(statementsOf(() -> service.list(new VideoPageRequest(5, 20)))).as("past the end").isEqualTo(2);
        }

        @Test
        void detailsSendTwoStatementsAndAMissingVideoOnlyOne() {
            Video video = saved("Lecture", NOW);
            jobs.add(IngestionJob.pendingFor(JobId.newId(), video.id(), NOW));
            jobs.add(IngestionJob.pendingFor(JobId.newId(), video.id(), NOW.plusSeconds(1)));

            assertThat(statementsOf(() -> service.details(video.id()))).isEqualTo(2);
            assertThat(statementsOf(() -> catchThrowable(() -> service.details(VideoId.newId()))))
                    .as("no job lookup for a video that does not exist").isEqualTo(1);
        }
    }

    private void useASingleConnection() {
        if (pool().getMaximumPoolSize() != 1) {
            pool().getHikariConfigMXBean().setMaximumPoolSize(1);
            pool().getHikariPoolMXBean().softEvictConnections();
        }
        assertThat(pool().getHikariPoolMXBean().getTotalConnections()).isLessThanOrEqualTo(1);
    }

    private static void assertSnapshotRead(Object[] settings) {
        assertThat(settings[0]).isEqualTo("repeatable read");
        assertThat(settings[1]).isEqualTo("on");
    }

    /** Nothing is borrowed, and the pool's one connection has the session defaults again. */
    private void assertConnectionReturnedClean() {
        assertThat(pool().getHikariPoolMXBean().getActiveConnections()).as("connections still borrowed").isZero();
        assertThat(jdbc.queryForObject("select current_setting('transaction_isolation')", String.class))
                .isEqualTo("read committed");
        assertThat(jdbc.queryForObject("select current_setting('transaction_read_only')", String.class)).isEqualTo("off");
        assertThat(jdbc.queryForObject("select current_setting('default_transaction_read_only')", String.class))
                .isEqualTo("off");
    }

    private void assertAWriteStillWorks() {
        saved("written after the read", NOW.plusSeconds(100));
    }

    private int backendPid() {
        return jdbc.queryForObject("select pg_backend_pid()", Integer.class);
    }

    private HikariDataSource pool() {
        return (HikariDataSource) dataSource;
    }

    private long statementsOf(Runnable call) {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        call.run();
        return statistics.getPrepareStatementCount();
    }

    private Video saved(String title, Instant createdAt) {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle(title), VideoFormat.MP4, 10, createdAt);
        videos.add(video);
        return video;
    }

    private void insertVideo(UUID id, Instant createdAt) {
        insertVideo(id, "videos/" + id + ".mp4", createdAt);
    }

    private void insertVideo(UUID id, String storageKey, Instant createdAt) {
        outside.update("insert into videos (id, title, storage_key, content_type, size_bytes, status, created_at)"
                        + " values (?, ?, ?, ?, ?, ?, ?)",
                id, "from another client", storageKey, "video/mp4", 10L, "UPLOADED",
                OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
    }

    private void insertJob(UUID id, UUID videoId, Instant createdAt) {
        OffsetDateTime at = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC);
        outside.update("insert into ingestion_jobs (id, video_id, status, submit_attempts, next_attempt_at, created_at,"
                + " updated_at) values (?, ?, 'PENDING', 0, ?, ?, ?)", id, videoId, at, at, at);
    }

    private static String sqlStateOf(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    /** The real repository, to be overridden where a test needs something to happen between queries. */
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

    /** Records, before each query, the settings of the transaction the query is about to run in. */
    private class ProbingVideos extends ForwardingVideos {

        final List<Object[]> settings = new ArrayList<>();

        ProbingVideos() {
            super(videos);
        }

        List<Integer> backends() {
            return settings.stream().map(row -> ((Number) row[2]).intValue()).distinct().toList();
        }

        private void probe() {
            settings.add((Object[]) entityManager.createNativeQuery(SETTINGS).getSingleResult());
        }

        @Override
        public Optional<Video> findById(VideoId id) {
            probe();
            return super.findById(id);
        }

        @Override
        public List<Video> findNewestFirst(VideoFilter filter, int offset, int limit) {
            probe();
            return super.findNewestFirst(filter, offset, limit);
        }

        @Override
        public long count(VideoFilter filter) {
            probe();
            return super.count(filter);
        }
    }
}
