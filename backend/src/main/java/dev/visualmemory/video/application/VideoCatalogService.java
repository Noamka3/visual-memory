package dev.visualmemory.video.application;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.PlatformTransactionManager;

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
 * <p>The transaction ({@link SnapshotRead}) contains the two queries and nothing else: results are
 * turned into responses after it ended.
 */
public class VideoCatalogService {

    private final VideoRepository videos;
    private final IngestionJobRepository jobs;
    private final SnapshotRead snapshot;

    public VideoCatalogService(
            VideoRepository videos, IngestionJobRepository jobs, PlatformTransactionManager transactionManager) {
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.jobs = Objects.requireNonNull(jobs, "job repository is required");
        this.snapshot = new SnapshotRead(transactionManager);
    }

    /** One page, newest first, and the number of videos in the catalog at the same moment. */
    public VideoPage list(VideoPageRequest request) {
        Objects.requireNonNull(request, "page request is required");
        return snapshot.read(() -> {
            List<Video> items = videos.findNewestFirst(request.filter(), request.offset(), request.size());
            return new VideoPage(items, request, videos.count(request.filter()));
        });
    }

    /**
     * The video and its latest job. A missing video costs one query: its job is not looked up.
     *
     * @throws VideoNotFoundException if no video has this id
     */
    public VideoDetails details(VideoId id) {
        Objects.requireNonNull(id, "video id is required");
        Optional<VideoDetails> details = snapshot.read(() -> videos.findById(id).map(this::withLatestJob));
        return details.orElseThrow(VideoNotFoundException::new);
    }

    private VideoDetails withLatestJob(Video video) {
        IngestionJob latestJob = jobs.findLatestForVideo(video.id()).orElse(null);
        return new VideoDetails(video, latestJob);
    }
}
