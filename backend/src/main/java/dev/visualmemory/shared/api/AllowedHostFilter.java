package dev.visualmemory.shared.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses requests for a host name that is not ours, before anything else looks at them (ARCHITECTURE §11.3).
 *
 * <p>A website can let its own name point to this computer (DNS rebinding). To the browser, the backend
 * then belongs to that website, so the page may read every answer. Only the {@code Host} header still
 * tells the difference: the browser puts the name of the website there, and a page cannot change it.
 *
 * <p>The header itself is read, not {@code getServerName()}: that can come from {@code X-Forwarded-Host},
 * which anybody can send. The port is not compared: it says nothing about who asks.
 *
 * <p>This is not a login. A program that is not a browser can send any name.
 */
@Component
@Order(AllowedHostFilter.AFTER_REQUEST_ID)
class AllowedHostFilter extends OncePerRequestFilter {

    /** The refusal then carries a request identifier, and the cross-site check comes afterwards. */
    static final int AFTER_REQUEST_ID = Ordered.HIGHEST_PRECEDENCE + 1;

    private static final Logger log = LoggerFactory.getLogger(AllowedHostFilter.class);
    /** A name, an IPv4 address, or an IPv6 address in brackets. */
    private static final String HOST = "[a-z0-9.-]+|\\[[0-9a-f:.]+]";
    private static final Pattern HOST_NAME = Pattern.compile(HOST);
    private static final Pattern HOST_WITH_OPTIONAL_PORT = Pattern.compile("(" + HOST + ")(:[0-9]{1,5})?");

    private final Set<String> allowedHosts;

    AllowedHostFilter(@Value("${app.allowed-hosts}") String allowedHosts) {
        this.allowedHosts = parse(allowedHosts);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!isForUs(request)) {
            log.warn("Refused a request for a host name that is not ours");
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean isForUs(HttpServletRequest request) {
        List<String> hosts = Collections.list(request.getHeaders(HttpHeaders.HOST));
        if (hosts.size() != 1) {
            return false;
        }
        Matcher host = HOST_WITH_OPTIONAL_PORT.matcher(hosts.getFirst().toLowerCase(Locale.ROOT));
        return host.matches() && allowedHosts.contains(host.group(1));
    }

    private static Set<String> parse(String configured) {
        Set<String> hosts = new HashSet<>();
        for (String entry : configured.split(",", -1)) {
            String host = entry.strip().toLowerCase(Locale.ROOT);
            if (!HOST_NAME.matcher(host).matches()) {
                throw new IllegalStateException("BACKEND_ALLOWED_HOSTS (app.allowed-hosts) must be a list of host"
                        + " names, separated by commas, without ports and wildcards. Remove the variable to allow"
                        + " only this computer.");
            }
            hosts.add(host);
        }
        return Set.copyOf(hosts);
    }
}
