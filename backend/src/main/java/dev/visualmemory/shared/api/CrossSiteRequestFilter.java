package dev.visualmemory.shared.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses changes that another website sends through the user's browser (CSRF). Without it, any
 * page the user visits could upload videos into the library: a browser sends a form with a file to
 * any address without asking first.
 *
 * <p>The browser itself adds the two headers read here, and a page cannot change them. A program
 * that is not a browser sends neither, and is accepted: it does not act for a user who is visiting
 * another site. This is not a login: whoever can reach the server directly can still use it.
 */
@Component
@Order(CrossSiteRequestFilter.AFTER_REQUEST_ID)
class CrossSiteRequestFilter extends OncePerRequestFilter {

    /** The refusal then carries a request identifier, and the body of the request was not read yet. */
    static final int AFTER_REQUEST_ID = Ordered.HIGHEST_PRECEDENCE + 1;

    private static final Logger log = LoggerFactory.getLogger(CrossSiteRequestFilter.class);
    private static final String FETCH_SITE_HEADER = "Sec-Fetch-Site";
    private static final String OUR_OWN_SITE = "same-origin";
    private static final Set<String> METHODS_WITHOUT_CHANGES = Set.of("GET", "HEAD", "OPTIONS");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean changesSomething = !METHODS_WITHOUT_CHANGES.contains(request.getMethod());
        if (changesSomething && isFromAnotherSite(request)) {
            log.warn("Refused a change that did not come from our own site");
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        chain.doFilter(request, response);
    }

    /** A browser that names an origin but not whether it is ours is refused too, to be on the safe side. */
    private static boolean isFromAnotherSite(HttpServletRequest request) {
        String fetchSite = request.getHeader(FETCH_SITE_HEADER);
        boolean isFromBrowser = fetchSite != null || request.getHeader(HttpHeaders.ORIGIN) != null;
        return isFromBrowser && !OUR_OWN_SITE.equals(fetchSite);
    }
}
