package dev.visualmemory.video.api;

import dev.visualmemory.shared.api.ApiProblem;
import dev.visualmemory.shared.api.DatabaseFailures;
import dev.visualmemory.shared.api.ServerErrorLog;
import dev.visualmemory.video.application.VideoNotFoundException;
import dev.visualmemory.video.application.VideoPageRequest;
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
 * Maps the catalog endpoints' failures to problem details (ARCHITECTURE §11.6). Runs before the
 * global handler and only for {@link VideoCatalogController}; unknown routes, wrong methods and
 * unacceptable media types are the global handler's.
 *
 * <p>Details are fixed texts chosen here, never an exception's message or a value from the
 * request. A database that cannot be reached is {@code 503}; a database or persistence error,
 * including stored data that breaks a domain rule, is {@code 500} ({@link DatabaseFailures}).
 * Client errors are logged at debug level, server errors as errors with class names only.
 */
@RestControllerAdvice(assignableTypes = VideoCatalogController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class VideoCatalogExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(VideoCatalogExceptionHandler.class);

    @ExceptionHandler(InvalidCatalogRequestException.class)
    ProblemDetail invalidRequest(InvalidCatalogRequestException ex, HttpServletRequest request) {
        String detail = switch (ex.reason()) {
            case INVALID_PAGINATION -> "'page' must be 0 or more and 'size' from 1 to " + VideoPageRequest.MAX_SIZE
                    + ", each a plain number given at most once, and page x size must not exceed "
                    + VideoPageRequest.MAX_OFFSET + ".";
            case UNEXPECTED_PARAMETER -> "The request contains a parameter that this endpoint does not accept.";
            case INVALID_VIDEO_ID -> "The video id must be a UUID.";
        };
        return clientError(HttpStatus.BAD_REQUEST, ex.reason().name(), detail, request);
    }

    @ExceptionHandler(VideoNotFoundException.class)
    ProblemDetail notFound(VideoNotFoundException ex, HttpServletRequest request) {
        return clientError(HttpStatus.NOT_FOUND, "VIDEO_NOT_FOUND", "No video exists with this id.", request);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail databaseFailure(RuntimeException ex, HttpServletRequest request) {
        if (DatabaseFailures.isUnavailable(ex)) {
            return serverError(HttpStatus.SERVICE_UNAVAILABLE, "DATABASE_UNAVAILABLE",
                    "The service is temporarily unavailable.", ex, request);
        }
        return serverError(HttpStatus.INTERNAL_SERVER_ERROR, "DATABASE_FAILED",
                "The request could not be completed.", ex, request);
    }

    private static ProblemDetail clientError(HttpStatus status, String code, String detail, HttpServletRequest request) {
        log.debug("Catalog request rejected: code={}", code);
        return ApiProblem.create(status, code, detail, request);
    }

    private static ProblemDetail serverError(
            HttpStatus status, String code, String detail, Exception ex, HttpServletRequest request) {
        ServerErrorLog.log(log, code, ApiProblem.route(request), ex);
        return ApiProblem.create(status, code, detail, request);
    }
}
