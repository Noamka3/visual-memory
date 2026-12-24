package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.support.LogEvents;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.coyote.CloseNowException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestIdFilterTest {

    static final String HEADER = "X-Request-ID";
    static final String MDC_KEY = "http.request.id";

    private final RequestIdFilter filter = new RequestIdFilter();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/videos");
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final AtomicReference<String> inChain = new AtomicReference<>();
    private final FilterChain recording = (chainRequest, chainResponse) -> inChain.set(MDC.get(MDC_KEY));

    @AfterEach
    void clearLogContext() {
        MDC.clear();
    }

    @Test
    void theRequestGetsAServerGeneratedIdInTheResponseAndInTheLogContextOfItsChain() throws Exception {
        filter.doFilter(request, response, recording);

        String id = response.getHeader(HEADER);
        assertThat(id).matches(LogEvents.REQUEST_ID);
        assertThat(inChain.get()).isEqualTo(id);
        assertThat(MDC.get(MDC_KEY)).as("removed once the request is done").isNull();
    }

    @Test
    void everyRequestGetsItsOwnId() throws Exception {
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            MockHttpServletResponse each = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/videos"), each, recording);
            ids.add(each.getHeader(HEADER));
        }

        assertThat(ids).hasSize(1_000).allMatch(id -> LogEvents.REQUEST_ID.matcher(id).matches());
    }

    /** A client's identifier is never trusted: it is neither answered back nor put in the log context. */
    @ParameterizedTest
    @MethodSource("incomingIds")
    void anIncomingIdIsIgnored(String incoming) throws Exception {
        request.addHeader(HEADER, incoming);

        filter.doFilter(request, response, recording);

        assertThat(response.getHeaders(HEADER)).singleElement().asString().matches(LogEvents.REQUEST_ID).isNotEqualTo(incoming);
        assertThat(inChain.get()).isEqualTo(response.getHeader(HEADER));
    }

    static Stream<String> incomingIds() {
        return Stream.of("client-chosen", "123e4567-e89b-42d3-a456-426614174000", "", " ", "\"},{\"log\":\"x",
                "a\tb\\c", "x".repeat(4_000));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void theLogContextIsClearedHoweverTheRequestEnds(Exception failure) {
        FilterChain failing = (chainRequest, chainResponse) -> {
            inChain.set(MDC.get(MDC_KEY));
            switch (failure) {
                case IOException io -> throw io;
                case ServletException servlet -> throw servlet;
                case RuntimeException runtime -> throw runtime;
                default -> throw new AssertionError(failure);
            }
        };

        assertThatThrownBy(() -> filter.doFilter(request, response, failing)).isSameAs(failure);

        assertThat(inChain.get()).isEqualTo(response.getHeader(HEADER)).matches(LogEvents.REQUEST_ID);
        assertThat(MDC.get(MDC_KEY)).isNull();
    }

    static Stream<Exception> failures() {
        return Stream.of(new IllegalStateException("runtime"), new IOException("io"), new ServletException("servlet"),
                new CloseNowException("aborted"));
    }

    /**
     * Tomcat sends a failed request to the error page in a second dispatch, which logs under the
     * same id. Spring recognises that dispatch by the error attributes Tomcat sets, not by its type.
     */
    @Test
    void theErrorDispatchKeepsTheRequestsId() throws Exception {
        filter.doFilter(request, response, recording);
        String id = response.getHeader(HEADER);
        request.setDispatcherType(DispatcherType.ERROR);
        request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/api/v1/videos");
        MockHttpServletResponse errorPage = new MockHttpServletResponse();

        filter.doFilter(request, errorPage, recording);

        assertThat(inChain.get()).isEqualTo(id);
        assertThat(errorPage.getHeader(HEADER)).isEqualTo(id);
        assertThat(MDC.get(MDC_KEY)).isNull();
    }

    @Test
    void theRequestsOwnIdIsSetAgainAfterTheResponseWasReset() throws Exception {
        filter.doFilter(request, response, (chainRequest, chainResponse) -> {
            inChain.set(MDC.get(MDC_KEY));
            chainResponse.reset();
            RequestIdFilter.restoreHeader(request, response);
        });

        assertThat(response.getHeaders(HEADER)).singleElement().asString().matches(LogEvents.REQUEST_ID).isEqualTo(inChain.get());
    }

    @Test
    void outsideTheFilterThereIsNoIdToRestore() {
        RequestIdFilter.restoreHeader(request, response);

        assertThat(response.getHeader(HEADER)).isNull();
    }
}
