package dev.visualmemory.shared.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Protects the threads of the server from requests that begin a body and do not go on (ARCHITECTURE §10.6).
 *
 * <p>Only so many requests with a body run at once that the others, such as the list of videos and the health
 * checks, always have threads left. Uploads have a much smaller limit of their own besides.
 */
@Component
@Order(FilterOrder.REQUEST_BODY)
class RequestBodyFilter extends OncePerRequestFilter {

    /** Of Tomcat's 200 threads. */
    static final int MAX_REQUESTS_WITH_A_BODY = 100;
    private static final String RETRY_AFTER_SECONDS = "10";
    private static final Logger log = LoggerFactory.getLogger(RequestBodyFilter.class);

    private final Semaphore places = new Semaphore(MAX_REQUESTS_WITH_A_BODY);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // "Chunked": the body comes in pieces, and its size is not known. Between the pieces Tomcat accepts so
        // much else that a slow client could go on for hours, and no part of our interface needs it.
        boolean isSizeUnknown = request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null;
        if (isSizeUnknown) {
            ApiProblem.sendError(request, response, HttpStatus.LENGTH_REQUIRED, "LENGTH_REQUIRED",
                    "A request with a body must state its size in the Content-Length header.");
            return;
        }
        boolean hasBody = request.getContentLengthLong() > 0;
        if (!hasBody) {
            chain.doFilter(request, response);
            return;
        }
        if (!places.tryAcquire()) {
            log.warn("Refused a request: too many others with a body are running");
            response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
            ApiProblem.sendError(request, response, HttpStatus.SERVICE_UNAVAILABLE, "TOO_MANY_REQUESTS",
                    "The server is busy with other requests. Try again in a moment.");
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            places.release();
        }
    }
}
