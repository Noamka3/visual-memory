package dev.visualmemory.video.application;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Reads the video catalog: one page of videos, or one video with its latest ingestion job.
 * Read-only; it never touches video files, the ai-service or the retrieval schema.
 *
 * <p>Each call runs its two queries in one new transaction that is read-only and
 * {@code REPEATABLE READ}. In PostgreSQL every statement of such a transaction sees the snapshot
 * taken by its first statement, so:
 * <ul>
 *   <li>a page and the catalog's total are counted from the same state;</li>
 *   <li>a video and its latest job are from the same state (a dispatcher that moves both between
 *       the two reads cannot produce a video in one state with a job in another).</li>
 * </ul>
 * This holds within one call only. Two calls, such as two pages requested one after the other,
 * see two snapshots: a video uploaded in between shifts the list, so it can appear on both pages.
 *
 * <p>The transaction holds one pooled connection and one snapshot for the duration of the two
 * queries and nothing else: results are turned into responses after it ended. It refuses to run
 * inside an existing transaction, because a joined transaction keeps its owner's isolation level.
 *
 * <p>A failing query is rethrown unchanged after the transaction was rolled back. If the rollback
 * fails as well (typically because the connection is gone), that failure is attached to the
 * original as suppressed and does not replace it: the first failure says what went wrong.
 */
public class VideoCatalogService {

    private static final TransactionDefinition SNAPSHOT_READ = snapshotReadDefinition();

    private final VideoRepository videos;
    private final IngestionJobRepository jobs;
    private final PlatformTransactionManager transactionManager;

    public VideoCatalogService(
            VideoRepository videos, IngestionJobRepository jobs, PlatformTransactionManager transactionManager) {
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.jobs = Objects.requireNonNull(jobs, "job repository is required");
        this.transactionManager = Objects.requireNonNull(transactionManager, "transaction manager is required");
    }

    /** One page, newest first, and the number of videos in the catalog at the same moment. */
    public VideoPage list(VideoPageRequest request) {
        Objects.requireNonNull(request, "page request is required");
        return inSnapshot(() -> {
            List<Video> items = videos.findNewestFirst(request.offset(), request.size());
            return new VideoPage(items, request, videos.count());
        });
    }

    /**
     * The video and its latest job. A missing video costs one query: its job is not looked up.
     *
     * @throws VideoNotFoundException if no video has this id
     */
    public VideoDetails details(VideoId id) {
        Objects.requireNonNull(id, "video id is required");
        Optional<VideoDetails> details = inSnapshot(() -> videos.findById(id).map(this::withLatestJob));
        return details.orElseThrow(VideoNotFoundException::new);
    }

    private VideoDetails withLatestJob(Video video) {
        IngestionJob latestJob = jobs.findLatestForVideo(video.id()).orElse(null);
        return new VideoDetails(video, latestJob);
    }

    private static TransactionDefinition snapshotReadDefinition() {
        DefaultTransactionDefinition definition = new DefaultTransactionDefinition();
        definition.setReadOnly(true);
        definition.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return definition;
    }

    private <T> T inSnapshot(Supplier<T> queries) {
        requireNoOuterTransaction();
        TransactionStatus transaction = transactionManager.getTransaction(SNAPSHOT_READ);
        T result;
        try {
            result = queries.get();
        } catch (RuntimeException | Error failure) {
            rollbackKeeping(failure, transaction);
            throw failure;
        }
        transactionManager.commit(transaction);
        return result;
    }

    private void rollbackKeeping(Throwable failure, TransactionStatus transaction) {
        try {
            transactionManager.rollback(transaction);
        } catch (RuntimeException | Error rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private static void requireNoOuterTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("the catalog must not be read inside an existing transaction");
        }
    }
}
