package dev.visualmemory.video.api;

import dev.visualmemory.video.application.UploadedVideo;

/** Body of {@code 201 Created}: the ids as UUID strings and the video's status. */
public record UploadVideoResponse(String videoId, String jobId, String status, String folderId) {

    static UploadVideoResponse from(UploadedVideo uploaded) {
        return new UploadVideoResponse(
                uploaded.videoId().value().toString(),
                uploaded.jobId().value().toString(),
                uploaded.status().name(),
                uploaded.folderId() == null ? null : uploaded.folderId().toString());
    }
}
