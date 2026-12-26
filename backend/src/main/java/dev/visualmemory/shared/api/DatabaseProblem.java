package dev.visualmemory.shared.api;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

/** The answer to a request that failed in the database; the failure is logged, never described. */
public final class DatabaseProblem {

    private DatabaseProblem() {
    }

    /** {@code 503} if the database cannot be reached, otherwise {@code 500} ({@link DatabaseFailures}). */
    public static ProblemDetail logAndCreate(Logger log, RuntimeException failure, HttpServletRequest request) {
        HttpStatus status = HttpStatus.INTERNAL_SERVER_ERROR;
        String code = "DATABASE_FAILED";
        String detail = "The request could not be completed.";
        if (DatabaseFailures.isUnavailable(failure)) {
            status = HttpStatus.SERVICE_UNAVAILABLE;
            code = "DATABASE_UNAVAILABLE";
            detail = "The service is temporarily unavailable.";
        }
        ServerErrorLog.log(log, code, ApiProblem.route(request), failure);
        return ApiProblem.create(status, code, detail, request);
    }
}
