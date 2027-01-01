package dev.visualmemory.video.api;

import dev.visualmemory.shared.api.ApiProblem;
import dev.visualmemory.video.application.UploadCapacity;
import dev.visualmemory.video.application.UploadRefusedException;
import dev.visualmemory.video.application.VideoStorageException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.multipart.MultipartResolver;

/**
 * Lets an upload in only if there is a place and disk space for it ({@link UploadCapacity}), and gives both
 * back when the request ends, however it ends.
 *
 * <p>This has to be a filter: Spring receives the whole body, up to 1 GB, before it calls a controller. And
 * it does so for every multipart request, whatever its path. So the same resolver is asked here, and not the
 * path.
 */
class UploadCapacityFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(UploadCapacityFilter.class);
    private static final String RETRY_AFTER_SECONDS = "10";
    private static final long UNKNOWN_LENGTH = -1;

    private final UploadCapacity capacity;
    private final MultipartResolver multipartResolver;
    private final long maxRequestBytes;

    UploadCapacityFilter(UploadCapacity capacity, MultipartResolver multipartResolver, long maxRequestBytes) {
        this.capacity = capacity;
        this.multipartResolver = multipartResolver;
        this.maxRequestBytes = maxRequestBytes;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !multipartResolver.isMultipart(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long requestBytes = request.getContentLengthLong();
        if (requestBytes == UNKNOWN_LENGTH) {
            refuse(request, response, HttpStatus.LENGTH_REQUIRED, "LENGTH_REQUIRED",
                    "A request with a body must state its size in the Content-Length header.");
            return;
        }
        if (requestBytes > maxRequestBytes) {
            refuse(request, response, HttpStatus.CONTENT_TOO_LARGE, ApiProblem.UPLOAD_TOO_LARGE,
                    ApiProblem.TOO_LARGE_DETAIL);
            return;
        }
        UploadCapacity.Place place;
        try {
            place = capacity.enter(requestBytes);
        } catch (UploadRefusedException refusal) {
            refuse(request, response, refusal.reason());
            return;
        } catch (VideoStorageException failure) {
            refuse(request, response, HttpStatus.INTERNAL_SERVER_ERROR, "STORAGE_FAILED", "The video could not be stored.");
            return;
        }
        try (place) {
            chain.doFilter(request, response);
        }
    }

    private static void refuse(
            HttpServletRequest request, HttpServletResponse response, UploadRefusedException.Reason reason)
            throws IOException {
        switch (reason) {
            case TOO_MANY_UPLOADS -> {
                response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS);
                refuse(request, response, HttpStatus.SERVICE_UNAVAILABLE, reason.name(),
                        "The server is receiving as many uploads as it can. Try again in a moment.");
            }
            case NOT_ENOUGH_DISK_SPACE -> refuse(request, response, HttpStatus.INSUFFICIENT_STORAGE, reason.name(),
                    "The server does not have enough free disk space for this upload.");
        }
    }

    private static void refuse(
            HttpServletRequest request, HttpServletResponse response, HttpStatus status, String code, String detail)
            throws IOException {
        log.warn("Refused an upload before receiving it: code={}", code);
        ApiProblem.sendError(request, response, status, code, detail);
    }
}
