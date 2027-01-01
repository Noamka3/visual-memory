package dev.visualmemory.shared.api;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The container's error page ({@code /error}) as a problem detail. Tomcat forwards here when an
 * error is not answered by Spring MVC, for example after it rejected a request body it could not
 * read. Spring Boot's default error page would answer with its own JSON, which includes the
 * request path; it is not created while this controller exists.
 *
 * <p>The status is the one the container recorded; the body has the status's fixed code and text
 * and {@code instance} is always {@code about:blank}, because the request path is untrusted. A
 * direct request to {@code /error} has no recorded status and is answered as not found.
 */
@RestController
class ProblemErrorController implements ErrorController {

    static final String PATH = "/error";
    private static final Logger log = LoggerFactory.getLogger(ProblemErrorController.class);
    private static final String ERROR_DISPATCH = "(error dispatch)";

    @RequestMapping(PATH)
    ResponseEntity<ProblemDetail> error(HttpServletRequest request, HttpServletResponse response) {
        if (response.isCommitted()) {
            // The container includes this page even after a response that had started was aborted
            // (AbortedResponseFilter); anything written here would be appended to that body.
            return null;
        }
        HttpStatusCode status = recordedStatus(request);
        ProblemDetail problem = ApiProblem.sentOrForStatus(status, request);
        problem.setInstance(ApiProblem.NO_ROUTE);
        if (status.is5xxServerError()
                && request.getAttribute(RequestDispatcher.ERROR_EXCEPTION) instanceof Throwable failure) {
            ServerErrorLog.log(log, ApiProblem.code(problem), ERROR_DISPATCH, failure);
        }
        return ResponseEntity.status(status).body(problem);
    }

    private static HttpStatusCode recordedStatus(HttpServletRequest request) {
        Object status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        if (status instanceof Integer code && code >= 400 && code <= 599) {
            return HttpStatusCode.valueOf(code);
        }
        return HttpStatus.NOT_FOUND;
    }
}
