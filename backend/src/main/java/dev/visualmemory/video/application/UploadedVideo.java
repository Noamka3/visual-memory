package dev.visualmemory.video.application;

import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoStatus;
import java.util.Objects;

/** A committed upload: the new video and the ingestion job created with it. */
public record UploadedVideo(VideoId videoId, JobId jobId, VideoStatus status) {

    public UploadedVideo {
        Objects.requireNonNull(videoId, "video id is required");
        Objects.requireNonNull(jobId, "job id is required");
        Objects.requireNonNull(status, "status is required");
    }
}
