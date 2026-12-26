package dev.visualmemory.video.application;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoStatus;
import java.util.Objects;

/**
 * A committed upload: the new video and the ingestion job created with it.
 *
 * @param folderId the folder the video was saved in; {@code null} for none
 */
public record UploadedVideo(VideoId videoId, JobId jobId, VideoStatus status, FolderId folderId) {

    public UploadedVideo {
        Objects.requireNonNull(videoId, "video id is required");
        Objects.requireNonNull(jobId, "job id is required");
        Objects.requireNonNull(status, "status is required");
    }
}
