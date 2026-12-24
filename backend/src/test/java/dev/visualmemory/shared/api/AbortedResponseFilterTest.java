package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.support.LogEvents;
import jakarta.servlet.FilterChain;
import org.apache.coyote.CloseNowException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The filter that closes a started response a handler could not complete, and the last-resort
 * handler's part in that contract ({@link GlobalExceptionHandler#handleUnexpected}): it writes
 * nothing into a started response and marks it for the filter instead, and still answers with a
 * {@code 500} when the response has not started.
 */
@ExtendWith(OutputCaptureExtension.class)
class AbortedResponseFilterTest {

    private static final String MARKER = "MARKER-77c0";

    private final AbortedResponseFilter filter = new AbortedResponseFilter();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/videos/x/content");
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void aStartedResponseMarkedAsAbortedEndsWithTomcatsCloseSignalAfterTheChainRan() {
        boolean[] chainRan = {false};
        FilterChain chain = (chainRequest, chainResponse) -> {
            chainRan[0] = true;
            response.setCommitted(true);
            AbortedResponseFilter.abort(request);
        };

        assertThatThrownBy(() -> filter.doFilter(request, response, chain))
                .isExactlyInstanceOf(CloseNowException.class)
                .hasMessage("the response was aborted after it had started")
                .hasNoCause();
        assertThat(chainRan[0]).isTrue();
    }

    @Test
    void anOrdinaryRequestPassesThrough() {
        assertThatCode(() -> filter.doFilter(request, response, (chainRequest, chainResponse) ->
                response.setCommitted(true))).doesNotThrowAnyException();
    }

    /** Before the response starts a handler can still answer properly; closing would hide that answer. */
    @Test
    void aMarkOnAResponseThatHasNotStartedDoesNotCloseTheConnection() {
        assertThatCode(() -> filter.doFilter(request, response, (chainRequest, chainResponse) ->
                AbortedResponseFilter.abort(request))).doesNotThrowAnyException();
    }

    @Test
    void theLastResortHandlerWritesNothingIntoAStartedResponseAndMarksIt(CapturedOutput output) throws Exception {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        request.setRequestURI("/api/v1/videos/" + MARKER + "/content");
        response.setCommitted(true);

        assertThat(handler.handleUnexpected(new IllegalStateException(MARKER), request, response)).isNull();

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.messages()).contains("code=INTERNAL_ERROR").contains("java.lang.IllegalStateException")
                .contains("route=(no route),");
        assertThat(logs.text()).doesNotContain(MARKER);
        assertThatThrownBy(() -> filter.doFilter(request, response, (chainRequest, chainResponse) -> { }))
                .isInstanceOf(CloseNowException.class);
    }

    @Test
    void theLastResortHandlerStillAnswersWhenTheResponseHasNotStarted() {
        assertThat(new GlobalExceptionHandler().handleUnexpected(new IllegalStateException(MARKER), request, response)
                .getStatus()).isEqualTo(500);
    }
}
