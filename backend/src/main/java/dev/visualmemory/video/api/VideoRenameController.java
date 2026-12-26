package dev.visualmemory.video.api;

import dev.visualmemory.video.application.VideoRenameService;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoTitle;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code PUT /api/v1/videos/{id}/title}: gives a video a new title (ARCHITECTURE §11.11). Errors
 * become problem details in {@link VideoCatalogExceptionHandler}.
 */
@RestController
class VideoRenameController {

    private final VideoRenameService renaming;

    VideoRenameController(VideoRenameService renaming) {
        this.renaming = Objects.requireNonNull(renaming, "video rename service is required");
    }

    @PutMapping(path = VideoRoutes.VIDEO_TITLE, consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void rename(@PathVariable("id") String id, @RequestBody RenameVideoRequest body, HttpServletRequest request) {
        VideoId videoId = VideoCatalogParameters.videoId(request, id);
        VideoTitle title = VideoCatalogParameters.title(body.title());
        renaming.rename(videoId, title);
    }
}
