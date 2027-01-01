package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.ServletWebRequest;

@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {

    private static final String MARKER = "MARKER-5d21";

    /** Spring MVC answers some of its own exceptions with a 5xx. The handler logs those, by class name only. */
    @Test
    void aFrameworkServerErrorIsA500ProblemLoggedOnceWithClassNamesOnly(CapturedOutput output) throws Exception {
        ServletWebRequest request = new ServletWebRequest(
                new MockHttpServletRequest("GET", "/api/v1/videos"), new MockHttpServletResponse());

        ResponseEntity<Object> response =
                new GlobalExceptionHandler().handleException(new HttpMessageNotWritableException(MARKER), request);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).isInstanceOfSatisfying(ProblemDetail.class,
                problem -> assertThat(ApiProblem.code(problem)).isEqualTo("INTERNAL_ERROR"));
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.atLevel("ERROR")).extracting(LogEvents.Event::message).containsExactly(
                "API request failed: code=INTERNAL_ERROR, route=(no route), "
                        + "exceptions=org.springframework.http.converter.HttpMessageNotWritableException");
        assertThat(logs.text()).doesNotContain(MARKER);
    }

    /** For example if a list cannot be written to its end. The client has a part of it, and the log says why. */
    @Test
    void afterTheAnswerHasBegunTheErrorIsOnlyLoggedAndStillWithoutItsText(CapturedOutput output) throws Exception {
        MockHttpServletResponse begun = new MockHttpServletResponse();
        begun.setCommitted(true);
        ServletWebRequest request = new ServletWebRequest(new MockHttpServletRequest("GET", "/api/v1/videos"), begun);

        ResponseEntity<Object> response =
                new GlobalExceptionHandler().handleException(new HttpMessageNotWritableException(MARKER), request);

        assertThat(response).isNull();
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.events()).extracting(LogEvents.Event::message).singleElement().asString()
                .startsWith("API request failed: code=INTERNAL_ERROR");
        assertThat(logs.text()).doesNotContain(MARKER);
    }
}
