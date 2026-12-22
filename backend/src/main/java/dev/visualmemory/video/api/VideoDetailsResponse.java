package dev.visualmemory.video.api;

import dev.visualmemory.video.application.VideoDetails;
import dev.visualmemory.video.domain.Video;

/**
 * One video's details: the fields of {@link VideoSummaryResponse}, where to play it and its
 * latest ingestion job.
 *
 * @param playbackUrl relative to the backend's base URL. The content endpoint is added in step
 *                    1.9; until then this URL answers 404.
 * @param latestJob   {@code null} if the video has no job
 */
public record VideoDetailsResponse(
        String videoId,
        String title,
        String status,
        String contentType,
        long sizeBytes,
        Long durationMs,
        String createdAt,
        String playbackUrl,
        LatestJobResponse latestJob) {

    static VideoDetailsResponse from(VideoDetails details) {
        Video video = details.video();
        VideoSummaryResponse summary = VideoSummaryResponse.from(video);
        return new VideoDetailsResponse(
                summary.videoId(),
                summary.title(),
                summary.status(),
                summary.contentType(),
                summary.sizeBytes(),
                summary.durationMs(),
                summary.createdAt(),
                VideoRoutes.playbackUrl(video.id()),
                details.job().map(LatestJobResponse::from).orElse(null));
    }
}
