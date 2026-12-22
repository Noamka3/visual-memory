package dev.visualmemory.video.application;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.video.domain.Video;
import java.util.Objects;
import java.util.Optional;

/**
 * A video and its most recently created ingestion job, read from one database snapshot.
 *
 * @param latestJob {@code null} if the video has no job. An upload always creates one, but the
 *                  schema does not require it.
 */
public record VideoDetails(Video video, IngestionJob latestJob) {

    public VideoDetails {
        Objects.requireNonNull(video, "video is required");
        if (latestJob != null && !latestJob.videoId().equals(video.id())) {
            throw new IllegalArgumentException("the job belongs to another video");
        }
    }

    public Optional<IngestionJob> job() {
        return Optional.ofNullable(latestJob);
    }
}
