package dev.visualmemory.video.api;

import dev.visualmemory.video.application.VideoContent;
import dev.visualmemory.video.application.VideoContentService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import java.util.Optional;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET} and {@code HEAD /api/v1/videos/{id}/content}: the stored video file, whole or one
 * byte range of it (ARCHITECTURE §8.1 and §11.7).
 *
 * <p>This class decides what to send; Spring's resource converter sends it, copying through a
 * small buffer, so a file is never held in memory:
 * <ul>
 *   <li>the whole file or one range: an {@link InputStreamResource} over exactly the promised
 *       bytes ({@link StoredBytes}), with the length and, for a range, {@code Content-Range} set
 *       here. Spring applies its own {@code Range} handling to every other kind of resource, and
 *       would serve a range that this class decided to ignore (several ranges, an unknown unit,
 *       {@code If-Range});</li>
 *   <li>{@code HEAD}: the headers of the whole file and no body. {@code Range} is defined for
 *       {@code GET} only, and the file is not opened.</li>
 * </ul>
 * The {@code Range} header is read only after the video was found: HTTP evaluates it only when the
 * answer without it would be {@code 200}, so an unknown id is {@code 404} whatever the header says.
 * Everything is validated before the response is started, so an error is always a problem detail
 * and never carries media headers. Errors are mapped in {@link VideoCatalogExceptionHandler}.
 */
@RestController
class VideoContentController {

    private static final String NO_SNIFF = "nosniff";

    private final VideoContentService contents;

    VideoContentController(VideoContentService contents) {
        this.contents = Objects.requireNonNull(contents, "video content service is required");
    }

    @GetMapping(VideoRoutes.VIDEO_CONTENT)
    ResponseEntity<Resource> content(@PathVariable("id") String id, HttpServletRequest request) {
        VideoContent content = contents.locate(VideoCatalogParameters.videoId(request, id));
        Optional<RequestedRange.Part> part = RequestedRange.of(request).within(content.sizeBytes());
        if (part.isEmpty()) {
            return ResponseEntity.ok().headers(mediaHeaders(content)).contentLength(content.sizeBytes())
                    .body(bytesOf(content, 0, content.sizeBytes()));
        }
        RequestedRange.Part range = part.get();
        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT).headers(mediaHeaders(content))
                .header(HttpHeaders.CONTENT_RANGE,
                        "bytes " + range.start() + "-" + range.end() + "/" + content.sizeBytes())
                .contentLength(range.length())
                .body(bytesOf(content, range.start(), range.length()));
    }

    @RequestMapping(path = VideoRoutes.VIDEO_CONTENT, method = RequestMethod.HEAD)
    ResponseEntity<Void> contentHeaders(@PathVariable("id") String id, HttpServletRequest request) {
        VideoContent content = contents.locate(VideoCatalogParameters.videoId(request, id));
        return ResponseEntity.ok().headers(mediaHeaders(content)).contentLength(content.sizeBytes()).build();
    }

    /** The file is opened only when Spring starts writing the body. */
    private static Resource bytesOf(VideoContent content, long start, long length) {
        return new InputStreamResource(() -> StoredBytes.of(content.file(), start, length));
    }

    /** The content type is the one recorded at upload; the file's bytes are never inspected to guess it. */
    private static HttpHeaders mediaHeaders(VideoContent content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(content.format().mimeType()));
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        headers.set("X-Content-Type-Options", NO_SNIFF);
        return headers;
    }
}
