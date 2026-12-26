package dev.visualmemory.video.api;

import dev.visualmemory.folder.domain.FolderNotFoundException;
import dev.visualmemory.shared.api.AbortedResponseFilter;
import dev.visualmemory.shared.api.ApiProblem;
import dev.visualmemory.shared.api.DatabaseProblem;
import dev.visualmemory.shared.api.RequestIdFilter;
import dev.visualmemory.shared.api.ServerErrorLog;
import dev.visualmemory.video.application.VideoContentUnavailableException;
import dev.visualmemory.video.application.VideoInProcessingException;
import dev.visualmemory.video.application.VideoNotFoundException;
import dev.visualmemory.video.application.VideoPageRequest;
import dev.visualmemory.video.domain.VideoTitle;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.util.DisconnectedClientHelper;

/**
 * Maps the failures of the catalog endpoints (ARCHITECTURE §11.6), of the content endpoint (§11.7)
 * of moving a video (§11.8), of deleting one (§11.10) and of renaming one (§11.11). Runs before the
 * global handler and only for those controllers; unknown routes, wrong methods and unacceptable media types are the global handler's.
 *
 * <p>Details are fixed texts chosen here, never an exception's message or a value from the
 * request. A database that cannot be reached is {@code 503}; a database or persistence error,
 * including stored data that breaks a domain rule, is {@code 500} ({@link DatabaseProblem}).
 * Client errors are logged at debug level, server errors as errors with class names only.
 *
 * <p>A video's content is sent after its headers, so a failure while sending can arrive when the
 * response has already started. Nothing is written then: a second, JSON answer inside a video
 * stream would corrupt it ({@link #storageReadFailure}, {@link #writeFailure}).
 */
@RestControllerAdvice(assignableTypes = {
        VideoCatalogController.class, VideoFolderController.class, VideoDeletionController.class,
        VideoRenameController.class, VideoContentController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
class VideoCatalogExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(VideoCatalogExceptionHandler.class);
    private static final String CONTENT_UNAVAILABLE = "VIDEO_CONTENT_UNAVAILABLE";
    private static final String CONTENT_UNAVAILABLE_DETAIL = "The video's content cannot be served.";

    @ExceptionHandler(InvalidCatalogRequestException.class)
    ProblemDetail invalidRequest(InvalidCatalogRequestException ex, HttpServletRequest request) {
        String detail = switch (ex.reason()) {
            case INVALID_PAGINATION -> "'page' must be 0 or more and 'size' from 1 to " + VideoPageRequest.MAX_SIZE
                    + ", each a plain number given at most once, and page x size must not exceed "
                    + VideoPageRequest.MAX_OFFSET + ".";
            case UNEXPECTED_PARAMETER -> "The request contains a parameter that this endpoint does not accept.";
            case INVALID_VIDEO_ID -> "The video id must be a UUID.";
            case INVALID_FOLDER_ID -> "The folder id must be a UUID given at most once.";
            case INVALID_TITLE -> "The title must be 1 to " + VideoTitle.MAX_LENGTH
                    + " characters long, with at least one visible character.";
            case INVALID_TITLE_SEARCH -> "The title to search for must be 1 to " + VideoTitle.MAX_LENGTH
                    + " characters long, with at least one visible character, and given at most once.";
            case INVALID_RANGE -> "The Range header is not a valid byte range.";
        };
        return clientError(HttpStatus.BAD_REQUEST, ex.reason().name(), detail, request);
    }

    @ExceptionHandler(VideoNotFoundException.class)
    ProblemDetail notFound(VideoNotFoundException ex, HttpServletRequest request) {
        return clientError(HttpStatus.NOT_FOUND, "VIDEO_NOT_FOUND", "No video exists with this id.", request);
    }

    @ExceptionHandler(VideoInProcessingException.class)
    ProblemDetail inProcessing(VideoInProcessingException ex, HttpServletRequest request) {
        return clientError(HttpStatus.CONFLICT, "VIDEO_IN_PROCESSING",
                "The video is being processed. It can be deleted when the processing has ended.", request);
    }

    /** The body is this small problem, never video bytes; {@code Content-Range} tells the file's size. */
    @ExceptionHandler(RangeNotSatisfiableException.class)
    ResponseEntity<ProblemDetail> rangeNotSatisfiable(RangeNotSatisfiableException ex, HttpServletRequest request) {
        ProblemDetail problem = clientError(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, "RANGE_NOT_SATISFIABLE",
                "The requested range starts after the end of the video.", request);
        return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + ex.sizeBytes())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(VideoContentUnavailableException.class)
    ProblemDetail contentUnavailable(VideoContentUnavailableException ex, HttpServletRequest request) {
        return serverError(HttpStatus.INTERNAL_SERVER_ERROR, CONTENT_UNAVAILABLE, CONTENT_UNAVAILABLE_DETAIL, ex,
                request);
    }

    /**
     * The stored file could not be read while its content was being sent. Answered with a problem
     * only if the response has not started; the media headers already set are discarded first.
     */
    @ExceptionHandler(StoredFileReadException.class)
    ResponseEntity<ProblemDetail> storageReadFailure(
            StoredFileReadException ex, HttpServletRequest request, HttpServletResponse response) {
        ServerErrorLog.log(log, CONTENT_UNAVAILABLE, ApiProblem.route(request), ex);
        return problemUnlessStarted(request, response, ApiProblem.create(HttpStatus.INTERNAL_SERVER_ERROR,
                CONTENT_UNAVAILABLE, CONTENT_UNAVAILABLE_DETAIL, request));
    }

    /**
     * Writing the response failed. A client that went away is normal for video (seeking, closing
     * the page) and is not an error; there is nobody left to answer. Any other failure to write
     * is unexpected and reported as one.
     */
    @ExceptionHandler(IOException.class)
    ResponseEntity<ProblemDetail> writeFailure(
            IOException ex, HttpServletRequest request, HttpServletResponse response) {
        if (DisconnectedClientHelper.isClientDisconnectedException(ex)) {
            log.debug("Client disconnected while the response was sent");
            return null;
        }
        ProblemDetail problem = ApiProblem.forStatus(HttpStatus.INTERNAL_SERVER_ERROR, request);
        ServerErrorLog.log(log, ApiProblem.code(problem), ApiProblem.route(request), ex);
        return problemUnlessStarted(request, response, problem);
    }

    @ExceptionHandler(FolderNotFoundException.class)
    ProblemDetail folderNotFound(FolderNotFoundException ex, HttpServletRequest request) {
        return clientError(HttpStatus.NOT_FOUND, "FOLDER_NOT_FOUND", "No folder exists with this id.", request);
    }

    /**
     * A response that has started cannot change its status, and JSON appended to video bytes would
     * corrupt the stream: nothing more is written and the connection is closed
     * ({@link AbortedResponseFilter}).
     */
    private static ResponseEntity<ProblemDetail> problemUnlessStarted(
            HttpServletRequest request, HttpServletResponse response, ProblemDetail problem) {
        if (response.isCommitted()) {
            AbortedResponseFilter.abort(request);
            return null;
        }
        response.reset();
        RequestIdFilter.restoreHeader(request, response);
        return ResponseEntity.status(problem.getStatus()).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail databaseFailure(RuntimeException ex, HttpServletRequest request) {
        return DatabaseProblem.logAndCreate(log, ex, request);
    }

    private static ProblemDetail clientError(HttpStatus status, String code, String detail, HttpServletRequest request) {
        log.debug("Request rejected: code={}", code);
        return ApiProblem.create(status, code, detail, request);
    }

    private static ProblemDetail serverError(
            HttpStatus status, String code, String detail, Exception ex, HttpServletRequest request) {
        ServerErrorLog.log(log, code, ApiProblem.route(request), ex);
        return ApiProblem.create(status, code, detail, request);
    }
}
