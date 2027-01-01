package dev.visualmemory.shared.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Builds the RFC 9457 problem details every API error response uses: a fixed {@code detail}
 * text and a stable {@code code}, never an exception message or a value from the request.
 *
 * <p>{@code instance} is always set here, to the route template that matched (for example
 * {@code /api/v1/videos}) or to {@code about:blank} when none did, or when the template has a
 * variable ({@code /api/v1/videos/{id}} is not a valid URI). Otherwise Spring fills it with
 * the request URI, which would echo whatever path the client sent. Only a controller method's
 * route counts: an unknown path is matched by the static-resource catch-all {@code /**}, which is
 * not an API route.
 */
public final class ApiProblem {

    static final URI NO_ROUTE = URI.create("about:blank");
    static final String UNMATCHED_ROUTE = "(no route)";
    static final String CODE = "code";
    private static final String REFUSAL = ApiProblem.class.getName() + ".refusal";
    // Code and text of failures that several handlers report from different places.
    public static final String UPLOAD_FAILED = "UPLOAD_FAILED";
    public static final String UPLOAD_FAILED_DETAIL = "The upload could not be received.";
    public static final String UPLOAD_TOO_LARGE = "UPLOAD_TOO_LARGE";
    public static final String TOO_LARGE_DETAIL = "The request exceeds a size or part limit.";

    /** Codes and texts for errors known only by their status (framework and container errors). */
    private static final Map<HttpStatus, String> CODES = Map.of(
            HttpStatus.BAD_REQUEST, "BAD_REQUEST",
            HttpStatus.NOT_FOUND, "NOT_FOUND",
            HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED",
            HttpStatus.NOT_ACCEPTABLE, "NOT_ACCEPTABLE",
            HttpStatus.REQUEST_TIMEOUT, "REQUEST_TOO_SLOW",
            HttpStatus.CONTENT_TOO_LARGE, UPLOAD_TOO_LARGE,
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
            HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
            HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE");
    private static final Map<HttpStatus, String> DETAILS = Map.of(
            HttpStatus.NOT_FOUND, "No resource exists at this address.",
            HttpStatus.METHOD_NOT_ALLOWED, "This method is not supported here.",
            HttpStatus.REQUEST_TIMEOUT, "The request arrived too slowly, or stopped.",
            HttpStatus.CONTENT_TOO_LARGE, TOO_LARGE_DETAIL,
            HttpStatus.UNSUPPORTED_MEDIA_TYPE, "This request content type is not supported.",
            HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred.");

    private ApiProblem() {
    }

    /** Answers with this problem from a filter, by way of the error page ({@link ProblemErrorController}). */
    public static void sendError(
            HttpServletRequest request, HttpServletResponse response, HttpStatus status, String code, String detail)
            throws IOException {
        request.setAttribute(REFUSAL, create(status, code, detail, request));
        response.sendError(status.value());
    }

    /** The problem that a filter has sent, or else one for the status alone. */
    static ProblemDetail sentOrForStatus(HttpStatusCode status, HttpServletRequest request) {
        return request.getAttribute(REFUSAL) instanceof ProblemDetail sent ? sent : forStatus(status, request);
    }

    public static ProblemDetail create(HttpStatusCode status, String code, String detail, HttpServletRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty(CODE, code);
        problem.setInstance(instance(matchedRoute(request)));
        return problem;
    }

    /** A problem for an error known only by its status, with the status's fixed code and text. */
    public static ProblemDetail forStatus(HttpStatusCode statusCode, HttpServletRequest request) {
        HttpStatus status = HttpStatus.resolve(statusCode.value());
        String code = status == null ? "HTTP_" + statusCode.value() : CODES.getOrDefault(status, status.name());
        String detail = status == null ? "The request failed." : DETAILS.getOrDefault(status, status.getReasonPhrase() + ".");
        return create(statusCode, code, detail, request);
    }

    /** The stable code of a problem built here. */
    public static String code(ProblemDetail problem) {
        return (String) problem.getProperties().get(CODE);
    }

    /** The route template that matched, safe to log, or a fixed placeholder when none did. */
    public static String route(HttpServletRequest request) {
        String route = matchedRoute(request);
        return route == null ? UNMATCHED_ROUTE : route;
    }

    private static URI instance(String route) {
        if (route == null) {
            return NO_ROUTE;
        }
        try {
            return URI.create(route);
        } catch (IllegalArgumentException templateWithVariables) {
            return NO_ROUTE;
        }
    }

    private static String matchedRoute(HttpServletRequest request) {
        boolean controllerMethod =
                request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod;
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return controllerMethod && pattern instanceof String route ? route : null;
    }
}
