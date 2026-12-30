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
 * <p>The rows go first, in one transaction. The file is deleted only after that transaction
 * committed: a file without a row wastes space, but a row without a file is a broken video.
 */
public class VideoDeletionService {

    private static final Logger log = LoggerFactory.getLogger(VideoDeletionService.class);

    private final VideoRepository videos;
    private final IngestionJobRepository jobs;
    private final VideoThumbnailRepository thumbnails;
    private final VideoFileStorage storage;
    private final TransactionTemplate transaction;

    public VideoDeletionService(
            VideoRepository videos,
            IngestionJobRepository jobs,
            VideoThumbnailRepository thumbnails,
            VideoFileStorage storage,
            PlatformTransactionManager transactionManager) {
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.jobs = Objects.requireNonNull(jobs, "job repository is required");
        this.thumbnails = Objects.requireNonNull(thumbnails, "thumbnail repository is required");
        this.storage = Objects.requireNonNull(storage, "storage is required");
        this.transaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transaction manager is required"));
    }

    /**
     * Deletes the video. If only its file could not be deleted, the video is gone all the same, so
     * this is logged and not reported as a failure.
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
        StorageKey fileKey = transaction.execute(status -> deleteRows(id));
        deleteFile(fileKey);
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
        return video.storageKey();
    }

    private void deleteFile(StorageKey key) {
        try {
            storage.delete(key);
        } catch (RuntimeException failure) {
            log.error("Video deleted, but its stored file {} could not be deleted: {}",
                    key, failure.getClass().getName());
        }
    }
}
