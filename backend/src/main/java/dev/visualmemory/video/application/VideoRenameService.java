package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.util.Objects;

/** Gives videos a new title. */
public class VideoRenameService {

    private final VideoRepository videos;

    public VideoRenameService(VideoRepository videos) {
        this.videos = Objects.requireNonNull(videos, "video repository is required");
    }

    /** Only the title changes, so this is allowed at any time, also while the video is processed. */
    public void rename(VideoId videoId, VideoTitle title) {
        boolean videoExists = videos.rename(videoId, title);
        if (!videoExists) {
            throw new VideoNotFoundException();
        }
    }
}
