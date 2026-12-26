package dev.visualmemory.video.api;

import dev.visualmemory.video.application.VideoDeletionService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code DELETE /api/v1/videos/{id}}: deletes a video for good (ARCHITECTURE §11.10). Errors become
 * problem details in {@link VideoCatalogExceptionHandler}.
 */
@RestController
class VideoDeletionController {

    private final VideoDeletionService deletion;

    VideoDeletionController(VideoDeletionService deletion) {
        this.deletion = Objects.requireNonNull(deletion, "video deletion service is required");
    }

    @DeleteMapping(VideoRoutes.VIDEO)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable("id") String id, HttpServletRequest request) {
        deletion.delete(VideoCatalogParameters.videoId(request, id));
    }
}
