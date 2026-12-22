package dev.visualmemory.video.api;

import dev.visualmemory.video.application.UploadVideoService;
import dev.visualmemory.video.application.UploadedVideo;
import dev.visualmemory.video.application.VideoContentReadException;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartException;

/**
 * {@code POST /api/v1/videos}: uploads a video from a {@code multipart/form-data} request with a
 * {@code title} field and a {@code file} part, and answers {@code 201 Created} once the video and
 * its ingestion job are committed.
 *
 * <p>HTTP only: it checks the request's shape ({@link UploadRequestParts}), passes the title, the
 * file part's declared content type and its content to {@link UploadVideoService}, and builds the
 * response. Validation, storage and transactions are the service's. Errors become problem details
 * in {@link VideoApiExceptionHandler}.
 *
 * <p>Tomcat has already received the whole file into a temporary file (size threshold 0) and
 * enforced the size limits before this runs; Spring deletes the temporary file after the request.
 * If Tomcat could not read the body (the client disconnected, an invalid chunked encoding), it
 * records an error on the request ({@code jakarta.servlet.error.exception}). Spring's multipart
 * parsing then fails, but Spring 7.0 only logs that failure for such a request and still calls
 * this controller (checked in {@code DispatcherServlet.checkMultipart}). Reading the parts then
 * fails here; the failure is passed on as a {@link MultipartException}, so it is classified like
 * any other multipart failure ({@code GlobalExceptionHandler}).
 *
 * <p>This controller opens the content stream and always closes it. A failure to close it after the
 * upload succeeded is only logged: the video is committed, so the response stays 201.
 */
@RestController
class VideoUploadController {

    static final String ROUTE = "/api/v1/videos";

    private static final Logger log = LoggerFactory.getLogger(VideoUploadController.class);

    private final UploadVideoService uploadVideoService;

    VideoUploadController(UploadVideoService uploadVideoService) {
        this.uploadVideoService = Objects.requireNonNull(uploadVideoService, "upload service is required");
    }

    @PostMapping(path = ROUTE, consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<UploadVideoResponse> upload(HttpServletRequest request) {
        UploadRequestParts parts = readParts(request);
        UploadedVideo uploaded = upload(parts.title(), parts.file());
        URI location = URI.create(ROUTE + "/" + uploaded.videoId().value());
        return ResponseEntity.created(location).body(UploadVideoResponse.from(uploaded));
    }

    private static UploadRequestParts readParts(HttpServletRequest request) {
        try {
            return UploadRequestParts.from(request);
        } catch (IOException | ServletException ex) {
            throw new MultipartException("could not read the multipart request", ex);
        }
    }

    private UploadedVideo upload(String title, Part file) {
        InputStream content = open(file);
        UploadedVideo uploaded;
        try {
            uploaded = uploadVideoService.upload(title, file.getContentType(), content);
        } catch (RuntimeException | Error failure) {
            closeAfterFailure(content, failure);
            throw failure;
        }
        closeAfterSuccess(content, uploaded);
        return uploaded;
    }

    private static InputStream open(Part file) {
        try {
            return file.getInputStream();
        } catch (IOException ex) {
            throw new VideoContentReadException("could not open the uploaded file", ex);
        }
    }

    private static void closeAfterFailure(InputStream content, Throwable failure) {
        try {
            content.close();
        } catch (IOException | RuntimeException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    /** The upload is committed: a close failure must not turn it into an error. */
    private static void closeAfterSuccess(InputStream content, UploadedVideo uploaded) {
        try {
            content.close();
        } catch (IOException | RuntimeException closeFailure) {
            log.warn("Upload of video {} succeeded, but closing its temporary file failed: {}",
                    uploaded.videoId().value(), closeFailure.getClass().getName());
        }
    }
}
