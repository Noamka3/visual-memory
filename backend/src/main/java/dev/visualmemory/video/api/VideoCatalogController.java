package dev.visualmemory.video.api;

import dev.visualmemory.video.application.VideoCatalogService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/v1/videos} (one page of the catalog, newest first) and
 * {@code GET /api/v1/videos/{id}} (one video with its playback URL and latest ingestion job).
 *
 * <p>HTTP only: it reads the input strictly ({@link VideoCatalogParameters}), asks
 * {@link VideoCatalogService} and builds the response after the service's transaction ended.
 * Errors become problem details in {@link VideoCatalogExceptionHandler}.
 */
@RestController
class VideoCatalogController {

    private final VideoCatalogService catalog;

    VideoCatalogController(VideoCatalogService catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog service is required");
    }

    @GetMapping(path = VideoRoutes.VIDEOS, produces = MediaType.APPLICATION_JSON_VALUE)
    VideoPageResponse list(HttpServletRequest request) {
        return VideoPageResponse.from(catalog.list(VideoCatalogParameters.pageRequest(request)));
    }

    @GetMapping(path = VideoRoutes.VIDEO, produces = MediaType.APPLICATION_JSON_VALUE)
    VideoDetailsResponse details(@PathVariable("id") String id, HttpServletRequest request) {
        return VideoDetailsResponse.from(catalog.details(VideoCatalogParameters.videoId(request, id)));
    }
}
