package dev.visualmemory.video.api;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.video.application.VideoFolderService;
import dev.visualmemory.video.domain.VideoId;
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
 * {@code PUT /api/v1/videos/{id}/folder}: moves a video into a folder or out of its folder
 * (ARCHITECTURE §11.8). Errors become problem details in {@link VideoCatalogExceptionHandler}.
 */
@RestController
class VideoFolderController {

    private final VideoFolderService videoFolders;

    VideoFolderController(VideoFolderService videoFolders) {
        this.videoFolders = Objects.requireNonNull(videoFolders, "video folder service is required");
    }

    @PutMapping(path = VideoRoutes.VIDEO_FOLDER, consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void move(@PathVariable("id") String id, @RequestBody MoveVideoRequest body, HttpServletRequest request) {
        VideoId videoId = VideoCatalogParameters.videoId(request, id);
        FolderId folderId = body.folderId() == null ? null : VideoCatalogParameters.folderId(body.folderId());
        videoFolders.move(videoId, folderId);
    }
}
