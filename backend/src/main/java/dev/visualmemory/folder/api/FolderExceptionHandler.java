package dev.visualmemory.folder.api;

import dev.visualmemory.folder.application.FolderNotEmptyException;
import dev.visualmemory.folder.domain.FolderName;
import dev.visualmemory.folder.domain.FolderNameTakenException;
import dev.visualmemory.folder.domain.FolderNotFoundException;
import dev.visualmemory.folder.domain.FolderTooDeepException;
import dev.visualmemory.shared.api.ApiProblem;
import dev.visualmemory.shared.api.DatabaseProblem;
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
 * Maps the failures of the folder endpoints to problem details with fixed texts, never an
 * exception's message or a value from the request. Runs before the global handler, which answers
 * unknown routes, wrong methods and unreadable bodies.
 */
@RestControllerAdvice(assignableTypes = FolderController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class FolderExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(FolderExceptionHandler.class);

    @ExceptionHandler(InvalidFolderRequestException.class)
    ProblemDetail invalidRequest(InvalidFolderRequestException ex, HttpServletRequest request) {
        String detail = switch (ex.reason()) {
            case INVALID_FOLDER_ID -> "The folder id must be a UUID.";
            case INVALID_FOLDER_NAME -> "The name must be 1 to " + FolderName.MAX_LENGTH
                    + " characters long, with at least one visible character.";
            case UNEXPECTED_PARAMETER -> "The request contains a parameter that this endpoint does not accept.";
        };
        return clientError(HttpStatus.BAD_REQUEST, ex.reason().name(), detail, request);
    }

    @ExceptionHandler(FolderTooDeepException.class)
    ProblemDetail tooDeep(FolderTooDeepException ex, HttpServletRequest request) {
        return clientError(HttpStatus.BAD_REQUEST, "FOLDER_TOO_DEEP", "Only a course can contain folders.", request);
    }

    @ExceptionHandler(FolderNotFoundException.class)
    ProblemDetail notFound(FolderNotFoundException ex, HttpServletRequest request) {
        return clientError(HttpStatus.NOT_FOUND, "FOLDER_NOT_FOUND", "No folder exists with this id.", request);
    }

    @ExceptionHandler(FolderNameTakenException.class)
    ProblemDetail nameTaken(FolderNameTakenException ex, HttpServletRequest request) {
        return clientError(HttpStatus.CONFLICT, "FOLDER_NAME_TAKEN", "Another folder here already has this name.",
                request);
    }

    /** Carries the counts, so that the user can be asked with the numbers that are true now. */
    @ExceptionHandler(FolderNotEmptyException.class)
    ProblemDetail notEmpty(FolderNotEmptyException ex, HttpServletRequest request) {
        ProblemDetail problem = clientError(HttpStatus.CONFLICT, "FOLDER_NOT_EMPTY",
                "The folder contains videos or folders.", request);
        problem.setProperty("videoCount", ex.contents().videoCount());
        problem.setProperty("folderCount", ex.contents().folderCount());
        return problem;
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail databaseFailure(RuntimeException ex, HttpServletRequest request) {
        return DatabaseProblem.logAndCreate(log, ex, request);
    }

    private static ProblemDetail clientError(HttpStatus status, String code, String detail, HttpServletRequest request) {
        log.debug("Request rejected: code={}", code);
        return ApiProblem.create(status, code, detail, request);
    }
}
