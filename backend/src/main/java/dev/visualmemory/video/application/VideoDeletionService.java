package dev.visualmemory.video.application;

import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes a video for good: its picture, its ingestion jobs, its row and its file (ARCHITECTURE §11.10).
 *
 * <p>The rows go first, in one transaction, which also notes that the file is to be deleted. The file is
 * deleted only after that transaction committed: a row without a file would be a broken video. If the
 * backend stops in between, the next start deletes the file ({@link VideoFiles#finishInterruptedWork}).
 */
public class VideoDeletionService {

    private static final Logger log = LoggerFactory.getLogger(VideoDeletionService.class);

    private final VideoRepository videos;
    private final IngestionJobRepository jobs;
    private final VideoThumbnailRepository thumbnails;
    private final VideoFiles files;
    private final TransactionTemplate transaction;

    public VideoDeletionService(
            VideoRepository videos,
            IngestionJobRepository jobs,
            VideoThumbnailRepository thumbnails,
            VideoFiles files,
            PlatformTransactionManager transactionManager) {
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.jobs = Objects.requireNonNull(jobs, "job repository is required");
        this.thumbnails = Objects.requireNonNull(thumbnails, "thumbnail repository is required");
        this.files = Objects.requireNonNull(files, "video files are required");
        this.transaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transaction manager is required"));
    }

    /**
     * Deletes the video. If only its file could not be deleted, the video is gone all the same, so
     * this is logged and not reported as a failure; the next start tries again.
     *
     * @throws IllegalStateException      if called inside an active transaction, whose owner could
     *                                    still roll back after the file was deleted
     * @throws VideoNotFoundException     if no video has this id
     * @throws VideoInProcessingException if the ai-service is working on the video
     */
    public void delete(VideoId id) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("delete must not run inside an existing transaction");
        }
        StorageKey fileKey = deleteRowsAndCommit(id);
        files.delete(fileKey);
    }

    /** A failure can also come after the commit, so afterwards the video may exist or not. */
    private StorageKey deleteRowsAndCommit(VideoId id) {
        try {
            return transaction.execute(status -> deleteRows(id));
        } catch (VideoNotFoundException | VideoInProcessingException refusal) {
            throw refusal;
        } catch (RuntimeException failure) {
            log.error("Deleting video {} failed with {}; it may be deleted all the same",
                    id.value(), failure.getClass().getName());
            throw failure;
        }
    }

    /** @return the key of the file that no row points to once this transaction is committed */
    private StorageKey deleteRows(VideoId id) {
        Video video = videos.findAndLock(id).orElseThrow(VideoNotFoundException::new);
        boolean isInProcessing = jobs.findLatestForVideo(id)
                .filter(job -> job.status().isWithAiService())
                .isPresent();
        if (isInProcessing) {
            throw new VideoInProcessingException();
        }
        thumbnails.deleteForVideo(id);
        jobs.deleteAllForVideo(id);
        videos.delete(id);
        files.release(video.storageKey());
        return video.storageKey();
    }
}
