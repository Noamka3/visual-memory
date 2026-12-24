package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.shared.api.AbortedResponseFilter;
import dev.visualmemory.shared.api.ApiProblem;
import dev.visualmemory.support.LogEvents;
import java.io.IOException;
import org.apache.coyote.CloseNowException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * A failure to write a response that is not a client going away. No real request is known to
 * produce one, so the handler is called directly.
 */
@ExtendWith(OutputCaptureExtension.class)
class VideoCatalogExceptionHandlerTest {

    private static final String MARKER = "MARKER-9e41";
    /** Spring's {@code DisconnectedClientHelper} does not take this message for a client that went away. */
    private static final IOException WRITE_FAILURE = new IOException(MARKER + " disk error");

    private final VideoCatalogExceptionHandler handler = new VideoCatalogExceptionHandler();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/videos/x/content");
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @Test
    void aWriteFailureBeforeTheResponseStartedIsA500Problem(CapturedOutput output) {
        ResponseEntity<ProblemDetail> answer = handler.writeFailure(WRITE_FAILURE, request, response);

        assertThat(answer).as("a problem is answered").isNotNull();
        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(answer.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(ApiProblem.code(answer.getBody())).isEqualTo("INTERNAL_ERROR");
        assertLoggedOnceByClassNameOnly(output);
    }

    @Test
    void aWriteFailureAfterTheResponseStartedWritesNothingAndEndsTheConnection(CapturedOutput output) {
        response.setCommitted(true);

        assertThat(handler.writeFailure(WRITE_FAILURE, request, response)).isNull();

        assertThat(response.getContentAsByteArray()).isEmpty();
        assertLoggedOnceByClassNameOnly(output);
        // The handler only marks the request; the filter acts on the mark by ending the connection.
        assertThatThrownBy(() -> new AbortedResponseFilter().doFilter(request, response,
                (chainRequest, chainResponse) -> { })).isInstanceOf(CloseNowException.class);
    }

    private static void assertLoggedOnceByClassNameOnly(CapturedOutput output) {
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.from(VideoCatalogExceptionHandler.class)).singleElement().satisfies(event -> {
            assertThat(event.level()).isEqualTo("ERROR");
            assertThat(event.message()).startsWith("API request failed: code=INTERNAL_ERROR,")
                    .endsWith("exceptions=java.io.IOException");
        });
        assertThat(logs.text()).doesNotContain(MARKER);
    }
}
