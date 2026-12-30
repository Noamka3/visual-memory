package dev.visualmemory.video.application;

import dev.visualmemory.aiservice.AiServiceJob;
import dev.visualmemory.aiservice.AiServiceJobClient;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import java.util.Objects;
import java.util.Optional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Takes over the picture that the ai-service has chosen for a video (ARCHITECTURE §11.9).
 *
 * <ol>
 *   <li>Is the picture wanted? This only saves downloads that would be useless.</li>
 *   <li>Download it, while no transaction is open and no database connection is held.</li>
 *   <li>In one short transaction: lock the video, ask again whether the picture is wanted, and store it.</li>
 * </ol>
 *
 * <p>Only the answer under the lock counts. The picture is wanted if its job is the latest one of the
 * video and has not given a picture yet. So an older job never replaces the picture of a newer one, and
 * a repeated transfer changes nothing. That a newer job also stops the older one before it has a picture
 * itself is only certain if whoever creates the newer job locks the video first.
 *
 * <p>Nothing here removes a picture. After any failure the video has the picture that it had before; if
 * the outcome of the commit is unknown, it has either that one or the new one. The next transfer of the
 * same job finds out and does what is missing.
 */
public class VideoThumbnailService {

    private final AiServiceJobClient aiService;
    private final VideoRepository videos;
    private final IngestionJobRepository jobs;
    private final VideoThumbnailRepository thumbnails;
    private final TransactionTemplate transaction;

    public VideoThumbnailService(
            AiServiceJobClient aiService,
            VideoRepository videos,
            IngestionJobRepository jobs,
            VideoThumbnailRepository thumbnails,
            PlatformTransactionManager transactionManager) {
        this.aiService = Objects.requireNonNull(aiService, "ai-service client is required");
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.jobs = Objects.requireNonNull(jobs, "job repository is required");
        this.thumbnails = Objects.requireNonNull(thumbnails, "thumbnail repository is required");
        this.transaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transaction manager is required"));
    }

    /**
     * @param job what the ai-service has just said about the job. {@link AiServiceJobClient#findJob} has
     *            made sure that the job belongs to the video
     * @return whether the video has a new picture now
     * @throws IllegalStateException if called inside an active transaction, which the download would keep open
     * @throws dev.visualmemory.aiservice.AiServiceException if the picture could not be downloaded
     */
    public boolean transfer(AiServiceJob job) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("transfer must not run inside an existing transaction");
        }
        VideoId videoId = job.videoId();
        JobId jobId = job.jobId();
        if (!job.hasThumbnail() || !isWanted(videoId, jobId)) {
            return false;
        }
        Optional<byte[]> jpeg = aiService.fetchThumbnail(jobId);
        if (jpeg.isEmpty()) {
            return false;
        }
        return transaction.execute(status -> saveIfStillWanted(videoId, jobId, jpeg.get()));
    }

    private boolean saveIfStillWanted(VideoId videoId, JobId jobId, byte[] jpeg) {
        boolean videoExists = videos.findAndLock(videoId).isPresent();
        if (!videoExists || !isWanted(videoId, jobId)) {
            return false;
        }
        thumbnails.save(videoId, jobId, jpeg);
        return true;
    }

    private boolean isWanted(VideoId videoId, JobId jobId) {
        boolean isLatestJob = jobs.findLatestForVideo(videoId)
                .filter(latestJob -> latestJob.id().equals(jobId))
                .isPresent();
        boolean isAlreadyStored = thumbnails.findSourceJob(videoId)
                .filter(sourceJob -> sourceJob.equals(jobId))
                .isPresent();
        return isLatestJob && !isAlreadyStored;
    }
}
