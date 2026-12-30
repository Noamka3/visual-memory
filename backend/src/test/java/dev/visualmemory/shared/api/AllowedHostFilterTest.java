package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@ExtendWith(OutputCaptureExtension.class)
class AllowedHostFilterTest {

    private static final String THIS_COMPUTER = "localhost,127.0.0.1,[::1]";

    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final MockFilterChain application = new MockFilterChain();

    @ParameterizedTest
    @ValueSource(strings = {
        "localhost", "LocalHost", "localhost:8080", "127.0.0.1", "127.0.0.1:5173", "[::1]", "[::1]:8080"})
    void acceptsTheNamesOfThisComputerWithAnyPort(String host) throws Exception {
        filter(THIS_COMPUTER, requestFor(host));

        assertAccepted();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "attacker.example", "attacker.example:8080", "localhost.attacker.example", "attacker-localhost",
        "127.0.0.1.attacker.example", "localhost.", "127.1", "2130706433", "0.0.0.0", "[::]", "192.0.2.10"})
    void refusesEveryOtherName(String host) throws Exception {
        filter(THIS_COMPUTER, requestFor(host));

        assertRefused();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", " ", ":8080", "localhost:", "localhost:abc", "localhost:123456", "localhost:80:80", "::1", "[::1",
        "localhost, attacker.example", "localhost attacker.example", "user@localhost", "localhost/path",
        "localhost\nattacker.example", "http://localhost"})
    void refusesWhatIsNotAHost(String host) throws Exception {
        filter(THIS_COMPUTER, requestFor(host));

        assertRefused();
    }

    @Test
    void refusesARequestWithoutAHost() throws Exception {
        filter(THIS_COMPUTER, new MockHttpServletRequest("GET", "/api/v1/videos"));

        assertRefused();
    }

    @Test
    void refusesTwoHostsEvenIfTheFirstIsAllowed() throws Exception {
        MockHttpServletRequest request = requestFor("localhost");
        request.addHeader("Host", "attacker.example");

        filter(THIS_COMPUTER, request);

        assertRefused();
    }

    /** They say what a proxy has seen. Anybody can send them, so they neither open nor close anything. */
    @ParameterizedTest
    @ValueSource(strings = {"X-Forwarded-Host", "X-Forwarded-Server", "X-Original-Host"})
    void doesNotLookAtForwardedHeaders(String header) throws Exception {
        MockHttpServletRequest foreign = requestFor("attacker.example");
        foreign.addHeader(header, "localhost");
        foreign.addHeader("Forwarded", "host=localhost");

        filter(THIS_COMPUTER, foreign);

        assertRefused();
    }

    /** The server name can come from a forwarded header, the Host header cannot. */
    @Test
    void readsTheHeaderAndNotTheServerNameOfTheRequest() throws Exception {
        MockHttpServletRequest request = requestFor("attacker.example");
        request.setServerName("localhost");

        filter(THIS_COMPUTER, request);

        assertRefused();
    }

    @Test
    void acceptsExactlyTheConfiguredNames() throws Exception {
        filter(" backend , Library.example ", requestFor("library.example:443"));
        assertAccepted();

        MockHttpServletResponse second = new MockHttpServletResponse();
        new AllowedHostFilter("backend,library.example").doFilter(requestFor("localhost"), second, new MockFilterChain());
        assertThat(second.getStatus()).as("a list replaces the default").isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", " ", ",", "localhost,", "*", "*.example", "localhost:8080", "http://localhost", "::1", "a b"})
    void aListThatDoesNotNameHostsStopsTheStart(String configured) {
        assertThatThrownBy(() -> new AllowedHostFilter(configured))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("BACKEND_ALLOWED_HOSTS (app.allowed-hosts) must be a list of host names, separated by"
                        + " commas, without ports and wildcards. Remove the variable to allow only this computer.");
    }

    @Test
    void theRefusalIsLoggedWithoutTheForeignName(CapturedOutput output) throws Exception {
        filter(THIS_COMPUTER, requestFor("attacker.example"));

        assertThat(output).contains("Refused a request for a host name that is not ours")
                .doesNotContain("attacker.example");
    }

    private void filter(String allowedHosts, MockHttpServletRequest request) throws Exception {
        new AllowedHostFilter(allowedHosts).doFilter(request, response, application);
    }

    private static MockHttpServletRequest requestFor(String host) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/videos");
        request.addHeader("Host", host);
        return request;
    }

    private void assertAccepted() {
        assertThat(application.getRequest()).as("the application must see the request").isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    private void assertRefused() {
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(application.getRequest()).as("the application must not see the request").isNull();
    }
}
