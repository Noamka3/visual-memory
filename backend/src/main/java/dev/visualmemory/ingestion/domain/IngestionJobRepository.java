package dev.visualmemory.ingestion.domain;

import dev.visualmemory.video.domain.VideoId;
import java.util.Optional;

/** Port for storing ingestion jobs; implemented in the infrastructure layer. */
public interface IngestionJobRepository {

    /** Inserts a new job. Fails if a job with the same id exists or the video does not. */
    void add(IngestionJob job);

    /**
     * The job that was added to the video last, whatever its creation time says. This is certain as long as
     * whoever adds a further job to a video locks the video first; without that, two jobs that are added
     * at the same time are ordered by when they were inserted and not by when they were committed.
     */
    Optional<IngestionJob> findLatestForVideo(VideoId videoId);

    void deleteAllForVideo(VideoId videoId);
}
