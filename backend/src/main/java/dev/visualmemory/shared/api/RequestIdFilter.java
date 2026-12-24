package dev.visualmemory.shared.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Gives every request that reaches the application an identifier generated here: a random UUID,
 * sent back in the {@code X-Request-ID} response header and put into the logging MDC under
 * {@code http.request.id} (the ECS field), so that what the application logs while it handles
 * the request, on this thread, carries it. Tomcat's own events logged outside the filter, such as
 * its report of an exception that escaped the application, do not.
 *
 * <p>An {@code X-Request-ID} sent by the client is ignored, never echoed or logged: a client could
 * otherwise choose the identifier under which the server records its request. The error page
 * that Tomcat dispatches to after a failed request reuses the identifier of that request.
 *
 * <p>The MDC belongs to the thread, so the identifier is removed when the request leaves this
 * filter, however it ends; work handed to another thread or to another service does not carry it.
 * Requests that Tomcat rejects before any filter runs (a malformed request line, for example) get
 * no identifier. Code that clears the response's headers after this filter has run puts the header
 * back with {@link #restoreHeader}.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

    private static final String HEADER = "X-Request-ID";
    private static final String MDC_KEY = "http.request.id";
    private static final String ATTRIBUTE = RequestIdFilter.class.getName() + ".id";

    /** Sets the response header again, for code that has reset the response. */
    public static void restoreHeader(HttpServletRequest request, HttpServletResponse response) {
        if (request.getAttribute(ATTRIBUTE) instanceof String id) {
            response.setHeader(HEADER, id);
        }
    }

    /** The error dispatch is filtered too, so that what the error page logs carries the identifier. */
    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = request.getAttribute(ATTRIBUTE) instanceof String existing ? existing : UUID.randomUUID().toString();
        request.setAttribute(ATTRIBUTE, id);
        response.setHeader(HEADER, id);
        MDC.put(MDC_KEY, id);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }
}
