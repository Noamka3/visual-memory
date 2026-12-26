package dev.visualmemory.ingestion.domain;

import dev.visualmemory.video.domain.VideoId;
import java.util.Optional;

/** Port for storing ingestion jobs; implemented in the infrastructure layer. */
public interface IngestionJobRepository {

    /** Inserts a new job. Fails if a job with the same id exists or the video does not. */
    void add(IngestionJob job);

    /**
     * The video's most recently created job, shown in the video details. If several jobs share
     * the latest creation time, the one with the smallest id is returned, so the answer is stable.
     */
    Optional<IngestionJob> findLatestForVideo(VideoId videoId);

    void deleteAllForVideo(VideoId videoId);
}
