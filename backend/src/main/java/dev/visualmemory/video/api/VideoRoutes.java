package dev.visualmemory.video.api;

import dev.visualmemory.video.domain.VideoId;
import java.net.URI;

/**
 * The video API's routes, and the URLs built from them. Every URL is relative to the backend's
 * base URL and is built only from these constants and a video id: never from the request's
 * {@code Host} or forwarding headers, which a client controls.
 */
final class VideoRoutes {

    static final String VIDEOS = "/api/v1/videos";
    static final String VIDEO = VIDEOS + "/{id}";

    private VideoRoutes() {
    }

    /** Where the video's details are served. */
    static URI video(VideoId id) {
        return URI.create(VIDEOS + "/" + id.value());
    }

    /** Where the video's content will be served; the content endpoint does not exist before step 1.9. */
    static String playbackUrl(VideoId id) {
        return VIDEOS + "/" + id.value() + "/content";
    }
}
