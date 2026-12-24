package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.FileNotFoundException;
import java.lang.reflect.Method;
import java.net.URI;
import org.apache.coyote.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

/**
 * The container error page with every attribute Tomcat records for a failed request. Each one
 * carries a marker (a path, a message, an internal exception); none may reach the body or the log.
 */
@ExtendWith(OutputCaptureExtension.class)
class ProblemErrorControllerTest {

    private static final String MARKER = "MARKER-e41c";
    private static final String INTERNAL_PATH = "/srv/visual-memory/tmp/" + MARKER;

    private final ProblemErrorController controller = new ProblemErrorController();

    @Test
    void aServerErrorShowsNoPathMessageOrExceptionAndLogsClassNamesOnly(CapturedOutput output) {
        MockHttpServletRequest request = failedRequest(500);
        request.setAttribute(RequestDispatcher.ERROR_EXCEPTION,
                new IllegalStateException(MARKER, new FileNotFoundException(INTERNAL_PATH)));

        ProblemDetail problem = body(controller.error(request, new MockHttpServletResponse()), 500);

        assertSafe(problem, "INTERNAL_ERROR", "An unexpected error occurred.");
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.messages())
                .contains("code=INTERNAL_ERROR")
                .contains("java.lang.IllegalStateException <- java.io.FileNotFoundException");
        assertThat(logs.text()).doesNotContain(MARKER);
    }

    @Test
    void aClientErrorRecordedByTheContainerKeepsItsStatusAndIsNotLogged(CapturedOutput output) {
        MockHttpServletRequest request = failedRequest(400);
        request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, new BadRequestException(MARKER));

        ProblemDetail problem = body(controller.error(request, new MockHttpServletResponse()), 400);

        assertSafe(problem, "BAD_REQUEST", "Bad Request.");
        assertThat(LogEvents.of(output).text()).doesNotContain("API request failed").doesNotContain(MARKER);
    }

    @Test
    void aDirectRequestOrAnInvalidRecordedStatusIsNotFound() {
        assertSafe(body(controller.error(new MockHttpServletRequest("GET", ProblemErrorController.PATH), new MockHttpServletResponse()), 404),
                "NOT_FOUND", "No resource exists at this address.");

        MockHttpServletRequest invalid = failedRequest(200);
        assertSafe(body(controller.error(invalid, new MockHttpServletResponse()), 404), "NOT_FOUND", "No resource exists at this address.");

        MockHttpServletRequest beyondTheRange = failedRequest(600);
        assertSafe(body(controller.error(beyondTheRange, new MockHttpServletResponse()), 404), "NOT_FOUND", "No resource exists at this address.");
    }

    @ParameterizedTest
    @CsvSource({"503, SERVICE_UNAVAILABLE, Service Unavailable.", "599, HTTP_599, The request failed."})
    void everyRecordedServerErrorStatusUpTo599IsKept(int status, String code, String detail) {
        assertSafe(body(controller.error(failedRequest(status), new MockHttpServletResponse()), status), code, detail);
    }

    /** Tomcat includes the error page even after a response that had started; nothing may be added to it. */
    @Test
    void afterAResponseThatAlreadyStartedNothingIsWrittenOrLogged(CapturedOutput output) {
        MockHttpServletRequest request = failedRequest(500);
        request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, new IllegalStateException(MARKER));
        MockHttpServletResponse started = new MockHttpServletResponse();
        started.setCommitted(true);

        assertThat(controller.error(request, started)).isNull();
        assertThat(LogEvents.of(output).text()).doesNotContain("API request failed").doesNotContain(MARKER);
    }

    /**
     * A request as Tomcat forwards it to the error page, every attribute carrying the marker. Spring
     * MVC has matched it to this controller, as in a real dispatch: {@code /error} would be a valid
     * {@code instance}, so {@code about:blank} must come from the controller itself.
     */
    private static MockHttpServletRequest failedRequest(int status) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", ProblemErrorController.PATH);
        Method errorMethod = ReflectionUtils.findMethod(
                ProblemErrorController.class, "error", HttpServletRequest.class, HttpServletResponse.class);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, ProblemErrorController.PATH);
        request.setAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE,
                new HandlerMethod(new ProblemErrorController(), errorMethod));
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
        request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, "/api/v1/videos/" + MARKER);
        request.setAttribute(RequestDispatcher.ERROR_MESSAGE, MARKER + " " + INTERNAL_PATH);
        request.setAttribute(RequestDispatcher.ERROR_SERVLET_NAME, MARKER);
        request.setQueryString("q=" + MARKER);
        return request;
    }

    private static ProblemDetail body(ResponseEntity<ProblemDetail> response, int status) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getHeaders().isEmpty()).isTrue();
        return response.getBody();
    }

    /** Only the standard fields and the code, all fixed; nothing taken from the request. */
    private static void assertSafe(ProblemDetail problem, String code, String detail) {
        assertThat(problem.getProperties()).containsOnlyKeys("code").containsEntry("code", code);
        assertThat(problem.getDetail()).isEqualTo(detail);
        assertThat(problem.getInstance()).isEqualTo(URI.create("about:blank"));
        // No type means "about:blank" (RFC 9457); Spring leaves it unset and omits it from JSON.
        assertThat(problem.getType()).isNull();
        assertThat(problem.toString()).doesNotContain(MARKER).doesNotContain("/srv/").doesNotContain("/api/v1");
    }
}
