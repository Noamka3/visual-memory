package dev.visualmemory.video.api;

import dev.visualmemory.shared.api.ApiProblem;
import dev.visualmemory.shared.api.DatabaseFailures;
import dev.visualmemory.shared.api.ServerErrorLog;
import dev.visualmemory.video.application.VideoFileTooLargeException;
import dev.visualmemory.video.application.VideoStorageException;
import dev.visualmemory.video.application.VideoUploadOutcomeUnknownException;
import dev.visualmemory.video.application.VideoUploadReadException;
import dev.visualmemory.video.application.VideoUploadRejectedException;
import dev.visualmemory.video.domain.VideoTitle;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Maps the upload endpoint's failures to problem details (ARCHITECTURE §11.5). Runs before the
 * global handler and only for {@link VideoUploadController}; the catalog and content endpoints
 * have {@link VideoCatalogExceptionHandler}. It never sees errors raised before a controller is
 * chosen (multipart parsing, unknown route, wrong method or media type): Spring applies an advice
 * restricted to some controllers only when there is a handler. Those are the global handler's.
 *
 * <p>Details are fixed texts chosen here, never the exceptions' messages. Client errors (4xx) are
 * logged at debug level; server errors (5xx) as errors, with class names only
 * ({@link ServerErrorLog}).
 *
 * <p>An unknown commit outcome is reported without claiming that nothing was saved and without
 * suggesting a retry: the response carries the video id so the client can check it first.
 */
@RestControllerAdvice(assignableTypes = VideoUploadController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class VideoUploadExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(VideoUploadExceptionHandler.class);

    @ExceptionHandler(InvalidUploadRequestException.class)
    ProblemDetail invalidRequest(InvalidUploadRequestException ex, HttpServletRequest request) {
        String detail = switch (ex.reason()) {
            case INVALID_FOLDER_ID -> "The folder id must be a UUID.";
            case MISSING_FIELD, DUPLICATE_FIELD, UNEXPECTED_FIELD -> "The request must contain exactly one 'title' "
                    + "field and one 'file' part, at most one 'folderId' field, and nothing else.";
        };
        return clientError(HttpStatus.BAD_REQUEST, ex.reason().name(), detail, request);
    }

    @ExceptionHandler(VideoUploadRejectedException.class)
    ProblemDetail rejected(VideoUploadRejectedException ex, HttpServletRequest request) {
        return switch (ex.reason()) {
            case INVALID_TITLE -> clientError(HttpStatus.BAD_REQUEST, "INVALID_TITLE",
                    "The title must be 1 to " + VideoTitle.MAX_LENGTH + " characters long, with at least one visible character.", request);
            case EMPTY_FILE -> clientError(HttpStatus.BAD_REQUEST, "EMPTY_FILE", "The file is empty.", request);
            case UNSUPPORTED_CONTENT_TYPE -> clientError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_CONTENT_TYPE",
                    "The file's content type must be video/mp4 or video/webm.", request);
            case UNRECOGNIZED_CONTENT -> clientError(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNRECOGNIZED_CONTENT",
                    "The file is not a recognized MP4 or WebM video.", request);
            case CONTENT_TYPE_MISMATCH -> clientError(HttpStatus.BAD_REQUEST, "CONTENT_TYPE_MISMATCH",
                    "The file's declared content type does not match its content.", request);
        };
    }

    @ExceptionHandler(VideoFileTooLargeException.class)
    ProblemDetail tooLarge(VideoFileTooLargeException ex, HttpServletRequest request) {
        return clientError(HttpStatus.CONTENT_TOO_LARGE, ApiProblem.UPLOAD_TOO_LARGE,
                ApiProblem.TOO_LARGE_DETAIL, request);
    }

    @ExceptionHandler(VideoUploadReadException.class)
    ProblemDetail contentUnreadable(VideoUploadReadException ex, HttpServletRequest request) {
        return serverError(HttpStatus.INTERNAL_SERVER_ERROR, ApiProblem.UPLOAD_FAILED, ApiProblem.UPLOAD_FAILED_DETAIL,
                ex, request);
    }

    @ExceptionHandler(VideoStorageException.class)
    ProblemDetail storageFailed(VideoStorageException ex, HttpServletRequest request) {
        return serverError(HttpStatus.INTERNAL_SERVER_ERROR, "STORAGE_FAILED", "The video could not be stored.",
                ex, request);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail databaseFailure(RuntimeException ex, HttpServletRequest request) {
        if (DatabaseFailures.isUnavailable(ex)) {
            return serverError(HttpStatus.SERVICE_UNAVAILABLE, "DATABASE_UNAVAILABLE",
                    "The service is temporarily unavailable. The upload failed.", ex, request);
        }
        return serverError(HttpStatus.INTERNAL_SERVER_ERROR, "DATABASE_FAILED", "The upload failed.",
                ex, request);
    }

    @ExceptionHandler(VideoUploadOutcomeUnknownException.class)
    ProblemDetail outcomeUnknown(VideoUploadOutcomeUnknownException ex, HttpServletRequest request) {
        ProblemDetail problem = serverError(HttpStatus.INTERNAL_SERVER_ERROR, "UPLOAD_OUTCOME_UNKNOWN",
                "The upload could not be confirmed. The video may have been saved under the given videoId; "
                        + "check it before uploading the video again.", ex, request);
        problem.setProperty("videoId", ex.videoId().value().toString());
        return problem;
    }

    private static ProblemDetail clientError(HttpStatus status, String code, String detail, HttpServletRequest request) {
        log.debug("Upload rejected: code={}", code);
        return ApiProblem.create(status, code, detail, request);
    }

    private static ProblemDetail serverError(
            HttpStatus status, String code, String detail, Exception ex, HttpServletRequest request) {
        ServerErrorLog.log(log, code, ApiProblem.route(request), ex);
        return ApiProblem.create(status, code, detail, request);
    }
}
