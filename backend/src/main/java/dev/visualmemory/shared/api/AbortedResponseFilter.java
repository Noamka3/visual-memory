package dev.visualmemory.shared.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.apache.coyote.CloseNowException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Makes the server close the connection when a response failed after it had started.
 *
 * <p>Once the headers are sent, a failure can no longer be reported with a status. An exception
 * handler that simply ends the request leaves a keep-alive connection open with fewer bytes on it
 * than {@code Content-Length} promised: the client waits for the rest, and the next response on
 * that connection would be read as part of this one. The only signal left is to close the
 * connection, and a servlet container does that when the request ends with an exception.
 *
 * <p>A handler that has logged such a failure calls {@link #abort}; this filter then ends the
 * request with Tomcat's {@link CloseNowException}, which exists for exactly this: Tomcat closes
 * the connection and logs it at debug level only, while any other exception would be logged as an
 * error with a stack trace on top of the handler's own line. The exception carries a fixed
 * message and no cause. This ties the filter to Tomcat, as {@code MultipartFailures} already is.
 */
@Component
public class AbortedResponseFilter extends OncePerRequestFilter {

    private static final String ABORTED = AbortedResponseFilter.class.getName() + ".aborted";

    /** Marks a response that has started and cannot be completed. */
    public static void abort(HttpServletRequest request) {
        request.setAttribute(ABORTED, Boolean.TRUE);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        chain.doFilter(request, response);
        if (request.getAttribute(ABORTED) != null && response.isCommitted()) {
            throw new CloseNowException("the response was aborted after it had started");
        }
    }
}
