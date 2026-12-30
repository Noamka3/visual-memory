package dev.visualmemory.video.application;

import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;
import java.util.Optional;

/**
 * Port for the picture that stands for a video: one for each video at most, together with the job that
 * it came from. It is not part of {@link dev.visualmemory.video.domain.Video}, so that reading videos
 * never reads pictures.
 */
public interface VideoThumbnailRepository {

    /** The job that the video's picture came from, or empty if the video has none. Does not read the picture. */
    Optional<JobId> findSourceJob(VideoId videoId);

    /**
     * Stores the picture, or replaces the one that the video has. Fails without a transaction, because the
     * caller has to hold the lock of the video: only then is the decision to store it still right.
     *
     * @param sourceJob a job of this video
     */
    void save(VideoId videoId, JobId sourceJob, byte[] jpeg);

    /** Does nothing if the video has no picture. */
    void deleteForVideo(VideoId videoId);
}
