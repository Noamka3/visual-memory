package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CrossSiteRequestFilterTest {

    private static final String SITE = "Sec-Fetch-Site";
    private static final String ORIGIN = "Origin";

    private final CrossSiteRequestFilter filter = new CrossSiteRequestFilter();
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain application = new MockFilterChain();

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void refusesAChangeFromAnotherSite(String method) throws Exception {
        MockHttpServletRequest request = request(method);
        request.addHeader(SITE, "cross-site");

        filter.doFilter(request, response, application);

        assertRefused();
    }

    @ParameterizedTest
    @ValueSource(strings = {"same-site", "none", "something-new", ""})
    void refusesEveryValueExceptTheSameOrigin(String site) throws Exception {
        MockHttpServletRequest request = request("POST");
        request.addHeader(SITE, site);

        filter.doFilter(request, response, application);

        assertRefused();
    }

    @Test
    void refusesABrowserThatDoesNotSayWhereTheRequestComesFrom() throws Exception {
        MockHttpServletRequest request = request("POST");
        request.addHeader(ORIGIN, "http://another-site.example");

        filter.doFilter(request, response, application);

        assertRefused();
    }

    @Test
    void acceptsAChangeFromOurOwnSite() throws Exception {
        MockHttpServletRequest request = request("POST");
        request.addHeader(SITE, "same-origin");
        request.addHeader(ORIGIN, "http://127.0.0.1:5173");

        filter.doFilter(request, response, application);

        assertAccepted();
    }

    @Test
    void acceptsAChangeFromAProgramThatIsNotABrowser() throws Exception {
        filter.doFilter(request("POST"), response, application);

        assertAccepted();
    }

    /** Following a link to a video from another site is allowed. The browser keeps the answer from that site. */
    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "OPTIONS"})
    void acceptsARequestThatChangesNothing(String method) throws Exception {
        MockHttpServletRequest request = request(method);
        request.addHeader(SITE, "cross-site");
        request.addHeader(ORIGIN, "http://another-site.example");

        filter.doFilter(request, response, application);

        assertAccepted();
    }

    private static MockHttpServletRequest request(String method) {
        return new MockHttpServletRequest(method, "/api/v1/videos");
    }

    private void assertRefused() {
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(application.getRequest()).as("the application must not see the request").isNull();
    }

    private void assertAccepted() {
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(application.getRequest()).as("the application must see the request").isNotNull();
    }
}
