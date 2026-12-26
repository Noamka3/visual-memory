package dev.visualmemory.video.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoFilter;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The service's logic with in-memory collaborators; the database behaviour is in the integration test. */
class VideoCatalogServiceTest {

    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07.123456Z");

    private final List<String> calls = new ArrayList<>();
    private final RecordingTransactions transactions = new RecordingTransactions();
    private final FakeVideos videos = new FakeVideos();
    private final FakeJobs jobs = new FakeJobs();
    private final VideoCatalogService service = new VideoCatalogService(videos, jobs, transactions);

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void listReadsThePageAndTheTotalInOneReadOnlyRepeatableReadTransaction() {
        Video video = video();
        videos.page = List.of(video);
        videos.total = 41;

        VideoPage page = service.list(new VideoPageRequest(2, 20));

        assertThat(page.items()).containsExactly(video);
        assertThat(page.totalItems()).isEqualTo(41);
        assertThat(page.request()).isEqualTo(new VideoPageRequest(2, 20));
        assertThat(calls).containsExactly("begin", "findNewestFirst(40,20)", "count", "commit");
        assertThat(transactions.definition.isReadOnly()).isTrue();
        assertThat(transactions.definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Test
    void detailsReadsTheVideoAndItsLatestJobInOneTransaction() {
        Video video = video();
        IngestionJob job = IngestionJob.pendingFor(JobId.newId(), video.id(), NOW);
        videos.byId = Optional.of(video);
        jobs.latest = Optional.of(job);

        VideoDetails details = service.details(video.id());

        assertThat(details.video()).isEqualTo(video);
        assertThat(details.job()).contains(job);
        assertThat(calls).containsExactly("begin", "findById", "findLatestForVideo", "commit");
        assertThat(transactions.definition.isReadOnly()).isTrue();
        assertThat(transactions.definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    @Test
    void aVideoWithoutAJobHasNoLatestJob() {
        videos.byId = Optional.of(video());

        VideoDetails details = service.details(videos.byId.get().id());

        assertThat(details.job()).isEmpty();
        assertThat(details.latestJob()).isNull();
    }

    @Test
    void aMissingVideoIsNotFoundWithoutLookingUpAJobAndTheTransactionStillEnds() {
        VideoId id = VideoId.newId();

        assertThatThrownBy(() -> service.details(id))
                .isInstanceOf(VideoNotFoundException.class)
                .hasMessageNotContaining(id.toString());

        assertThat(calls).containsExactly("begin", "findById", "commit");
    }

    @Test
    void aFailingQueryRollsBackAndIsRethrownUnchanged() {
        IllegalStateException failure = new IllegalStateException("boom");
        videos.failure = failure;

        assertThatThrownBy(() -> service.list(new VideoPageRequest(0, 20))).isSameAs(failure);

        assertThat(calls).containsExactly("begin", "findNewestFirst(0,20)", "rollback");
    }

    @Test
    void aFailingRollbackIsAttachedToTheQueryFailureAndDoesNotReplaceIt() {
        IllegalStateException queryFailure = new IllegalStateException("query");
        IllegalStateException rollbackFailure = new IllegalStateException("rollback");
        videos.failure = queryFailure;
        transactions.rollbackFailure = rollbackFailure;

        assertThatThrownBy(() -> service.list(new VideoPageRequest(0, 20))).isSameAs(queryFailure);

        assertThat(queryFailure.getSuppressed()).containsExactly(rollbackFailure);
    }

    @Test
    void anErrorFromAQueryAlsoEndsTheTransactionAndIsRethrownUnchanged() {
        AssertionError error = new AssertionError("not an exception");
        videos.error = error;

        assertThatThrownBy(() -> service.list(new VideoPageRequest(0, 20))).isSameAs(error);

        assertThat(calls).containsExactly("begin", "findNewestFirst(0,20)", "rollback");
    }

    @Test
    void aTransactionThatCannotStartIsReportedAndNothingElseIsAttempted() {
        IllegalStateException beginFailure = new IllegalStateException("begin");
        transactions.beginFailure = beginFailure;

        assertThatThrownBy(() -> service.list(new VideoPageRequest(0, 20))).isSameAs(beginFailure);
        assertThatThrownBy(() -> service.details(VideoId.newId())).isSameAs(beginFailure);

        assertThat(calls).containsExactly("begin", "begin");
    }

    @Test
    void aFailingCommitIsReported() {
        IllegalStateException commitFailure = new IllegalStateException("commit");
        transactions.commitFailure = commitFailure;

        assertThatThrownBy(() -> service.list(new VideoPageRequest(0, 20))).isSameAs(commitFailure);
        assertThat(calls).containsExactly("begin", "findNewestFirst(0,20)", "count", "commit");
    }

    @Test
    void refusesToRunInsideAnExistingTransactionBeforeAnyQuery() {
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertThatThrownBy(() -> service.list(new VideoPageRequest(0, 20))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.details(VideoId.newId())).isInstanceOf(IllegalStateException.class);

        assertThat(calls).isEmpty();
    }

    @Test
    void aJobOfAnotherVideoIsNeverReportedAsThisVideosJob() {
        Video video = video();
        videos.byId = Optional.of(video);
        jobs.latest = Optional.of(IngestionJob.pendingFor(JobId.newId(), VideoId.newId(), NOW));

        assertThatThrownBy(() -> service.details(video.id())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingArguments() {
        assertThatThrownBy(() -> service.list(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.details(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new VideoCatalogService(null, jobs, transactions)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new VideoCatalogService(videos, null, transactions)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new VideoCatalogService(videos, jobs, null)).isInstanceOf(NullPointerException.class);
    }

    private static Video video() {
        return Video.uploaded(VideoId.newId(), new VideoTitle("Lecture"), VideoFormat.MP4, 10, NOW);
    }

    private final class RecordingTransactions implements PlatformTransactionManager {

        private TransactionDefinition definition;
        private RuntimeException beginFailure;
        private RuntimeException commitFailure;
        private RuntimeException rollbackFailure;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            this.definition = definition;
            calls.add("begin");
            if (beginFailure != null) {
                throw beginFailure;
            }
            return new SimpleTransactionStatus(true);
        }

        @Override
        public void commit(TransactionStatus status) {
            calls.add("commit");
            if (commitFailure != null) {
                throw commitFailure;
            }
        }

        @Override
        public void rollback(TransactionStatus status) {
            calls.add("rollback");
            if (rollbackFailure != null) {
                throw rollbackFailure;
            }
        }
    }

    private final class FakeVideos implements VideoRepository {

        private List<Video> page = List.of();
        private long total;
        private Optional<Video> byId = Optional.empty();
        private RuntimeException failure;
        private Error error;

        @Override
        public void add(Video video) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Video> findById(VideoId id) {
            calls.add("findById");
            return byId;
        }

        @Override
        public List<Video> findNewestFirst(VideoFilter filter, int offset, int limit) {
            calls.add("findNewestFirst(" + offset + "," + limit + ")");
            if (failure != null) {
                throw failure;
            }
            if (error != null) {
                throw error;
            }
            return page;
        }

        @Override
        public long count(VideoFilter filter) {
            calls.add("count");
            return total;
        }

        @Override
        public boolean rename(VideoId id, VideoTitle title) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean moveTo(VideoId id, FolderId folderId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Video> findAndLock(VideoId id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(VideoId id) {
            throw new UnsupportedOperationException();
        }
    }

    private final class FakeJobs implements IngestionJobRepository {

        private Optional<IngestionJob> latest = Optional.empty();

        @Override
        public void add(IngestionJob job) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<IngestionJob> findLatestForVideo(VideoId videoId) {
            calls.add("findLatestForVideo");
            return latest;
        }

        @Override
        public void deleteAllForVideo(VideoId videoId) {
            throw new UnsupportedOperationException();
        }
    }
}
