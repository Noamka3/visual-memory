package dev.visualmemory.shared.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Problem details for failures that are not specific to a feature: Spring MVC's own exceptions
 * (unknown route, wrong method or media type, size limits), multipart parsing failures, and a
 * last-resort 500 for anything unexpected.
 *
 * <p>Global on purpose: multipart parsing happens before a handler is chosen, and an advice
 * restricted to some controllers does not apply then. Feature handlers, such as the video API's,
 * run first ({@link Ordered#HIGHEST_PRECEDENCE}); this one runs last.
 *
 * <p>Spring's own error bodies can contain request values (for example the rejected media type),
 * so every body is rebuilt here with a fixed text and a stable code. Spring's headers are kept,
 * such as {@code Allow} on a 405 and {@code Accept} on a 415. Health endpoints return normal
 * responses and are not affected.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** Every response built by {@link ResponseEntityExceptionHandler} passes through here. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        HttpServletRequest servletRequest = servletRequest(request);
        ProblemDetail problem = ApiProblem.forStatus(statusCode, servletRequest);
        if (statusCode.is5xxServerError()) {
            ServerErrorLog.log(log, ApiProblem.code(problem), ApiProblem.route(servletRequest), ex);
        }
        HttpServletResponse response = ((NativeWebRequest) request).getNativeResponse(HttpServletResponse.class);
        if (response != null && response.isCommitted()) {
            // Too late for an answer. The inherited method would log the text of the exception.
            return null;
        }
        return super.handleExceptionInternal(ex, problem, headers, statusCode, request);
    }

    /**
     * A 405 like any other framework error. The inherited method would first log Spring's warning
     * ({@code PageNotFound}), which quotes the request's method: a line for a client error, with a value
     * the client chose (ARCHITECTURE §11.5).
     */
    @Override
    protected ResponseEntity<Object> handleHttpRequestMethodNotSupported(
            HttpRequestMethodNotSupportedException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        return handleExceptionInternal(ex, null, headers, status, request);
    }

    /**
     * Multipart failures other than size limits. A size limit is a
     * {@code MaxUploadSizeExceededException}, which is a {@link MultipartException} too, but the
     * inherited {@link ResponseEntityExceptionHandler} declares that exact type and Spring chooses
     * the handler with the closest declared type: it becomes a 413 through
     * {@link #handleExceptionInternal}, not here.
     */
    @ExceptionHandler(MultipartException.class)
    ProblemDetail handleMultipartFailure(MultipartException ex, HttpServletRequest request) {
        if (MultipartFailures.isClientFault(ex, request)) {
            return ApiProblem.create(HttpStatus.BAD_REQUEST, "MALFORMED_MULTIPART",
                    "The request is not a valid multipart/form-data request.", request);
        }
        ServerErrorLog.log(log, ApiProblem.UPLOAD_FAILED, ApiProblem.route(request), ex);
        return ApiProblem.create(HttpStatus.INTERNAL_SERVER_ERROR, ApiProblem.UPLOAD_FAILED,
                ApiProblem.UPLOAD_FAILED_DETAIL, request);
    }

    /**
     * A failure after the response started (possible while a video is being sent) cannot be
     * answered: a problem written now would land inside the body. It is logged and the connection
     * is closed instead ({@link AbortedResponseFilter}).
     */
    @ExceptionHandler(Exception.class)
    ProblemDetail handleUnexpected(Exception ex, HttpServletRequest request, HttpServletResponse response) {
        ProblemDetail problem = ApiProblem.forStatus(HttpStatus.INTERNAL_SERVER_ERROR, request);
        ServerErrorLog.log(log, ApiProblem.code(problem), ApiProblem.route(request), ex);
        if (response.isCommitted()) {
            AbortedResponseFilter.abort(request);
            return null;
        }
        return problem;
    }

    private static HttpServletRequest servletRequest(WebRequest request) {
        return ((NativeWebRequest) request).getNativeRequest(HttpServletRequest.class);
    }
}
