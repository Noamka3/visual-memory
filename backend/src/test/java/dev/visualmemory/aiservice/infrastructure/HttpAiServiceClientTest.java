package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceLivenessResponse;
import dev.visualmemory.aiservice.AiServiceReadinessResponse;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import dev.visualmemory.aiservice.ComponentStatus;
import dev.visualmemory.support.LogEvents;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/** Response handling against mocked HTTP responses (no network). */
@ExtendWith(OutputCaptureExtension.class)
class HttpAiServiceClientTest {

    private static final String BASE_URL = "http://ai-service.test";
    private static final String UP_BODY = "{\"status\":\"UP\",\"checks\":{\"database\":\"UP\"}}";
    private static final String DOWN_BODY = "{\"status\":\"DOWN\",\"checks\":{\"database\":\"DOWN\"}}";
    private static final String BODY_MARKER = "untrusted-body-marker";

    private MockRestServiceServer server;
    private HttpAiServiceClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        server = MockRestServiceServer.bindTo(builder).build();
        client = new HttpAiServiceClient(new AiServiceHttp(builder.build()));
    }

    private void respondToReadiness(HttpStatus status, MediaType contentType, String body) {
        server.expect(requestTo(BASE_URL + "/health/ready"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Accept", MediaType.APPLICATION_JSON_VALUE))
                .andRespond(withStatus(status).contentType(contentType).body(body));
    }

    private void respondToLiveness(HttpStatus status, String body) {
        server.expect(requestTo(BASE_URL + "/health"))
                .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    @Test
    void readsLiveness() {
        respondToLiveness(HttpStatus.OK, "{\"status\":\"UP\",\"service\":\"ai-service\"}");

        assertThat(client.checkLiveness()).isEqualTo(new AiServiceLivenessResponse(ComponentStatus.UP, "ai-service"));
        server.verify();
    }

    @Test
    void ignoresUnknownFieldsForForwardCompatibility() {
        respondToLiveness(HttpStatus.OK, "{\"status\":\"UP\",\"service\":\"ai-service\",\"version\":\"0.2.0\"}");

        assertThat(client.checkLiveness().service()).isEqualTo("ai-service");
    }

    @Test
    void readsReadinessWhenUp() {
        respondToReadiness(HttpStatus.OK, MediaType.APPLICATION_JSON, UP_BODY);

        AiServiceReadinessResponse readiness = client.checkReadiness();

        assertThat(readiness.isReady()).isTrue();
        assertThat(readiness.checks()).containsExactly(Map.entry("database", ComponentStatus.UP));
        server.verify();
    }

    @Test
    void treatsAConsistent503AsAValidNotReadyAnswer() {
        respondToReadiness(HttpStatus.SERVICE_UNAVAILABLE, MediaType.APPLICATION_JSON, DOWN_BODY);

        AiServiceReadinessResponse readiness = client.checkReadiness();

        assertThat(readiness.isReady()).isFalse();
        assertThat(readiness.checks()).containsExactly(Map.entry("database", ComponentStatus.DOWN));
    }

    /** The ai-service adds this check when it runs a worker. The database alone would be ready. */
    @Test
    void aStoppedWorkerIsAValidNotReadyAnswer() {
        respondToReadiness(HttpStatus.SERVICE_UNAVAILABLE, MediaType.APPLICATION_JSON,
                "{\"status\":\"DOWN\",\"checks\":{\"database\":\"UP\",\"worker\":\"DOWN\"}}");

        assertThat(client.checkReadiness().isReady()).isFalse();
    }

    @Test
    void acceptsJsonWithCharset() {
        respondToReadiness(HttpStatus.OK, MediaType.parseMediaType("application/json;charset=UTF-8"), UP_BODY);

        assertThat(client.checkReadiness().isReady()).isTrue();
    }

    @ParameterizedTest(name = "HTTP {0} -> unavailable")
    @CsvSource({"500", "502", "504"})
    void reportsServerErrorsAsUnavailable(int status) {
        respondToReadiness(HttpStatus.valueOf(status), MediaType.APPLICATION_JSON, DOWN_BODY);

        assertThatThrownBy(client::checkReadiness)
                .isInstanceOf(AiServiceUnavailableException.class)
                .hasMessage("AI service returned HTTP " + status + ".");
    }

    @Test
    void reportsA503OnLivenessAsUnavailable() {
        respondToLiveness(HttpStatus.SERVICE_UNAVAILABLE, "{\"status\":\"DOWN\",\"service\":\"ai-service\"}");

        assertThatThrownBy(client::checkLiveness).isInstanceOf(AiServiceUnavailableException.class);
    }

    @ParameterizedTest(name = "HTTP {0} -> invalid")
    @CsvSource({"201", "204", "302", "400", "404"})
    void rejectsUnexpectedStatuses(int status) {
        respondToReadiness(HttpStatus.valueOf(status), MediaType.APPLICATION_JSON, UP_BODY);

        assertThatThrownBy(client::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessageContaining("unexpected HTTP " + status);
    }

    @Test
    void rejectsNonJsonContent() {
        respondToReadiness(HttpStatus.OK, MediaType.TEXT_HTML, "<html>" + BODY_MARKER + "</html>");

        assertThatThrownBy(client::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessageContaining("content type is not JSON");
    }

    @Test
    void reportsA503WithoutJsonAsUnavailable() {
        respondToReadiness(HttpStatus.SERVICE_UNAVAILABLE, MediaType.TEXT_HTML, "<html>proxy error</html>");

        assertThatThrownBy(client::checkReadiness)
                .isInstanceOf(AiServiceUnavailableException.class)
                .hasMessage("AI service returned HTTP 503 without a JSON body.");
    }

    @Test
    void reportsA503WithoutContentTypeAsUnavailable() {
        server.expect(requestTo(BASE_URL + "/health/ready"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).body("Service Unavailable"));

        assertThatThrownBy(client::checkReadiness).isInstanceOf(AiServiceUnavailableException.class);
    }

    @Test
    void rejectsAnEncodingErrorAsInvalidNotUnavailable() {
        byte[] utf32BomFollowedByGarbage = {0, 0, (byte) 0xFE, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        server.expect(requestTo(BASE_URL + "/health/ready"))
                .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON).body(utf32BomFollowedByGarbage));

        assertThatThrownBy(client::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessageStartingWith("Invalid AI service response: unreadable body");
    }

    @Test
    void rejectsAResponseWithoutContentType() {
        server.expect(requestTo(BASE_URL + "/health/ready")).andRespond(withStatus(HttpStatus.OK).body(UP_BODY));

        assertThatThrownBy(client::checkReadiness).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    @ParameterizedTest(name = "[{index}] {1}")
    @CsvSource(delimiter = '|', value = {
        "{\"status\":\"UP\",\"checks\":{\"database\":\"UP\"}                 | truncated JSON",
        "[]                                                                    | wrong JSON shape",
        "{\"status\":\"DOWN\",\"status\":\"UP\",\"checks\":{\"database\":\"UP\"}} | status named twice",
        "{\"status\":\"UP\",\"checks\":{\"database\":\"DOWN\",\"database\":\"UP\"}} | check named twice",
        "{\"status\":\"MAYBE\",\"checks\":{\"database\":\"UP\"}}              | unknown status value",
        "{\"status\":0,\"checks\":{\"database\":\"UP\"}}                      | status is a number",
        "{\"status\":\"UP\",\"checks\":{\"database\":\"SOMETIMES\"}}          | unknown check value",
        "null                                                                  | JSON null body",
    })
    void rejectsMalformedBodies(String body, String description) {
        respondToReadiness(HttpStatus.OK, MediaType.APPLICATION_JSON, body);

        assertThatThrownBy(client::checkReadiness).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    @Test
    void rejectsAnEmptyBody() {
        respondToReadiness(HttpStatus.OK, MediaType.APPLICATION_JSON, "");

        assertThatThrownBy(client::checkReadiness).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    @ParameterizedTest(name = "[{index}] {2}")
    @CsvSource(delimiter = '|', value = {
        "200 | {\"checks\":{\"database\":\"UP\"}}                          | status missing",
        "200 | {\"status\":\"UP\"}                                         | checks missing",
        "200 | {\"status\":\"UP\",\"checks\":{}}                           | checks empty",
        "200 | {\"status\":\"UP\",\"checks\":{\"database\":null}}          | check without status",
        "200 | {\"status\":\"UP\",\"checks\":{\"\":\"UP\"}}                | check without name",
        "200 | {\"status\":\"DOWN\",\"checks\":{\"database\":\"DOWN\"}}    | 200 but DOWN",
        "503 | {\"status\":\"UP\",\"checks\":{\"database\":\"UP\"}}        | 503 but UP",
        "200 | {\"status\":\"UP\",\"checks\":{\"database\":\"DOWN\"}}      | UP with a DOWN check",
        "503 | {\"status\":\"DOWN\",\"checks\":{\"database\":\"UP\"}}      | DOWN with all checks UP",
        "503 | {\"status\":\"DOWN\",\"checks\":{\"database\":null}}        | 503 with a check without status",
    })
    void rejectsIncompleteOrContradictoryReadiness(int status, String body, String description) {
        respondToReadiness(HttpStatus.valueOf(status), MediaType.APPLICATION_JSON, body);

        assertThatThrownBy(client::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessageStartingWith("Invalid AI service response");
    }

    @ParameterizedTest(name = "[{index}] {1}")
    @CsvSource(delimiter = '|', value = {
        "{\"status\":\"DOWN\",\"service\":\"ai-service\"} | 200 but DOWN",
        "{\"status\":\"UP\"}                              | service missing",
        "{\"status\":\"UP\",\"service\":\" \"}            | service blank",
        "{\"service\":\"ai-service\"}                     | status missing",
        "null                                             | JSON null body",
    })
    void rejectsIncompleteOrContradictoryLiveness(String body, String description) {
        respondToLiveness(HttpStatus.OK, body);

        assertThatThrownBy(client::checkLiveness).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    @Test
    void logsEachInvalidResponseExactlyOnce(CapturedOutput output) {
        respondToReadiness(HttpStatus.OK, MediaType.APPLICATION_JSON, DOWN_BODY);

        assertThatThrownBy(client::checkReadiness).isInstanceOf(AiServiceInvalidResponseException.class);

        assertThat(LogEvents.of(output).countMessages("AI service call /health/ready failed")).isEqualTo(1);
    }

    @Test
    void logsEachUnavailableResponseExactlyOnce(CapturedOutput output) {
        respondToReadiness(HttpStatus.INTERNAL_SERVER_ERROR, MediaType.APPLICATION_JSON, DOWN_BODY);

        assertThatThrownBy(client::checkReadiness).isInstanceOf(AiServiceUnavailableException.class);

        assertThat(LogEvents.of(output).countMessages("AI service call /health/ready failed")).isEqualTo(1);
    }

    @Test
    void neverLogsOrExposesResponseBodies(CapturedOutput output) {
        respondToReadiness(HttpStatus.OK, MediaType.APPLICATION_JSON, "{\"status\":\"" + BODY_MARKER + "\"}");

        assertThatThrownBy(client::checkReadiness)
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessageNotContaining(BODY_MARKER)
                .hasNoCause();
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.from(AiServiceHttp.class)).singleElement().satisfies(event -> {
            assertThat(event.level()).isEqualTo("WARN");
            assertThat(event.message()).startsWith("AI service call /health/ready failed: ");
        });
        assertThat(logs.text()).as("the body, and the service's address").doesNotContain(BODY_MARKER)
                .doesNotContain("ai-service.test");
    }
}
