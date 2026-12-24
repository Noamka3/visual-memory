package dev.visualmemory.video.api;

import dev.visualmemory.video.domain.VideoId;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;

/**
 * The video API's routes, the URLs built from them, and the check for the path parameters that
 * route matching ignores. Every URL is relative to the backend's base URL and is built only from
 * these constants and a video id: never from the request's {@code Host} or forwarding headers,
 * which a client controls.
 */
final class VideoRoutes {

    static final String VIDEOS = "/api/v1/videos";
    static final String VIDEO = VIDEOS + "/{id}";
    static final String VIDEO_CONTENT = VIDEO + "/content";

    private VideoRoutes() {
    }

    /** Where the video's details are served. */
    static URI video(VideoId id) {
        return URI.create(VIDEOS + "/" + id.value());
    }

    /** Where the video's content is served ({@link #VIDEO_CONTENT}). */
    static String playbackUrl(VideoId id) {
        return VIDEOS + "/" + id.value() + "/content";
    }

    /** {@code /api/v1/videos;name=value}: Spring ignores the part after ';' when matching the route. */
    static boolean hasPathParameters(HttpServletRequest request) {
        return request.getRequestURI().indexOf(';') >= 0;
    }
}
