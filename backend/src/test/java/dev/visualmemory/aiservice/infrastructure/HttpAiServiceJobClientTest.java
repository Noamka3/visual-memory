package dev.visualmemory.aiservice.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import dev.visualmemory.aiservice.AiServiceException;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceJob;
import dev.visualmemory.aiservice.AiServiceJobStatus;
import dev.visualmemory.aiservice.AiServiceJobUnknownException;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.support.LogEvents;
import dev.visualmemory.video.domain.VideoId;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/** What each answer about a job means, against mocked HTTP responses (no network). */
@ExtendWith(OutputCaptureExtension.class)
class HttpAiServiceJobClientTest {

    private static final String BASE_URL = "http://ai-service.test";
    private static final JobId JOB = new JobId(UUID.fromString("0b5a1c86-4f0e-4a4e-9a57-2f4bb0a3f001"));
    private static final VideoId VIDEO = new VideoId(UUID.fromString("7c0f2f54-6f3d-4b0a-8a52-9d1b8c5ee002"));
    private static final String JOB_PATH = "/v1/index-jobs/" + JOB;
    private static final String THUMBNAIL_PATH = JOB_PATH + "/thumbnail";
    private static final String JSON = "application/json";
    private static final String PROBLEM = "application/problem+json";
    private static final String JPEG = "image/jpeg";
    private static final byte[] PICTURE = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
    private static final String MARKER = "untrusted-marker";

    /** The two questions, for the rules that hold for both. */
    enum Question {
        STATE(JOB_PATH) {
            @Override
            void ask(HttpAiServiceJobClient client) {
                client.findJob(JOB, VIDEO);
            }
        },
        THUMBNAIL(THUMBNAIL_PATH) {
            @Override
            void ask(HttpAiServiceJobClient client) {
                client.fetchThumbnail(JOB);
            }
        };

        private final String path;

        Question(String path) {
            this.path = path;
        }

        abstract void ask(HttpAiServiceJobClient client);
    }

    private MockRestServiceServer server;
    private HttpAiServiceJobClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        server = MockRestServiceServer.bindTo(builder).build();
        client = new HttpAiServiceJobClient(new AiServiceHttp(builder.build()));
    }

    private void respond(String path, int status, String contentType, byte[] body) {
        HttpHeaders headers = new HttpHeaders();
        if (contentType != null) {
            headers.set("Content-Type", contentType);
        }
        server.expect(requestTo(BASE_URL + path)).andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.valueOf(status)).headers(headers).body(body));
    }

    private void respond(String path, int status, String contentType, String body) {
        respond(path, status, contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    private static String job(String members) {
        return "{\"jobId\":\"" + JOB + "\",\"videoId\":\"" + VIDEO + "\"," + members + "}";
    }

    private static String problem(String code) {
        return "{\"title\":\"Not Found\",\"status\":404,\"detail\":\"" + MARKER + "\",\"code\":\"" + code + "\"}";
    }

    // --- The state of a job ---------------------------------------------------------------------

    @Test
    void readsTheStateOfAJob() {
        server.expect(requestTo(BASE_URL + JOB_PATH))
                .andExpect(header("Accept", "application/json, application/problem+json"))
                .andRespond(withStatus(HttpStatus.OK).header("Content-Type", JSON).body(job("\"status\":\"RUNNING\","
                        + "\"currentStep\":\"speech\",\"durationMs\":734167,\"hasThumbnail\":true,\"error\":null")));

        assertThat(client.findJob(JOB, VIDEO)).isEqualTo(
                new AiServiceJob(JOB, VIDEO, AiServiceJobStatus.RUNNING, "speech", 734167L, true, null));
        server.verify();
    }

    @ParameterizedTest
    @EnumSource(AiServiceJobStatus.class)
    void knowsEveryStatus(AiServiceJobStatus status) {
        respond(JOB_PATH, 200, JSON, job("\"status\":\"" + status + "\",\"hasThumbnail\":false"));

        assertThat(client.findJob(JOB, VIDEO).status()).isEqualTo(status);
    }

    @Test
    void ignoresMembersItDoesNotKnow() {
        respond(JOB_PATH, 200, JSON, job("\"status\":\"QUEUED\",\"hasThumbnail\":false,\"addedLater\":{\"x\":1}"));

        assertThat(client.findJob(JOB, VIDEO).durationMs()).isNull();
    }

    @ParameterizedTest(name = "{1}")
    @CsvSource(delimiter = '|', value = {
        "\"hasThumbnail\":false                                          | status missing",
        "\"status\":null,\"hasThumbnail\":false                          | status null",
        "\"status\":\"PAUSED\",\"hasThumbnail\":false                    | unknown status",
        "\"status\":\"running\",\"hasThumbnail\":false                   | status in small letters",
        "\"status\":\"\",\"hasThumbnail\":false                          | status empty",
        "\"status\":1,\"hasThumbnail\":false                             | status is a number",
        "\"status\":\"RUNNING\"                                          | thumbnail not mentioned",
        "\"status\":\"RUNNING\",\"hasThumbnail\":\"maybe\"               | thumbnail neither true nor false",
        "\"status\":\"RUNNING\",\"hasThumbnail\":\"true\"                | thumbnail is a text",
        "\"status\":\"RUNNING\",\"hasThumbnail\":1                       | thumbnail is a number",
        "\"status\":\"RUNNING\",\"hasThumbnail\":false,\"durationMs\":1.9 | duration with a fraction",
        "\"status\":\"RUNNING\",\"hasThumbnail\":false,\"durationMs\":\"5\" | duration is a number in a text",
        "\"status\":\"RUNNING\",\"hasThumbnail\":false,\"durationMs\":0  | duration zero",
        "\"status\":\"RUNNING\",\"hasThumbnail\":false,\"durationMs\":-5 | duration negative",
        "\"status\":\"RUNNING\",\"hasThumbnail\":false,\"durationMs\":\"long\" | duration is a text",
    })
    void refusesAnIncompleteOrImpossibleState(String members, String description) {
        respond(JOB_PATH, 200, JSON, job(members));

        assertThatThrownBy(() -> client.findJob(JOB, VIDEO)).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    /** Which of the two counts is not defined (RFC 8259, section 4), so neither is believed. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "\"jobId\":\"0b5a1c86-4f0e-4a4e-9a57-2f4bb0a3f001\"",
        "\"videoId\":\"7c0f2f54-6f3d-4b0a-8a52-9d1b8c5ee002\"",
        "\"status\":\"RUNNING\"",
        "\"hasThumbnail\":true",
        "\"durationMs\":5",
        "\"error\":null",
        "\"\\u0073tatus\":\"RUNNING\"",
        "\"addedLater\":1,\"addedLater\":2",
        "\"addedLater\":{\"x\":1,\"x\":2}",
    })
    void refusesAStateThatNamesAMemberTwice(String second) {
        String members = "\"status\":\"RUNNING\",\"hasThumbnail\":true,\"durationMs\":5,\"error\":null";
        respond(JOB_PATH, 200, JSON, job(members));
        respond(JOB_PATH, 200, JSON, job(members + "," + second));

        assertThat(client.findJob(JOB, VIDEO).hasThumbnail()).as("without the second one").isTrue();
        assertThatThrownBy(() -> client.findJob(JOB, VIDEO))
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage("Invalid AI service response: unreadable body (StreamReadException).");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"", "null", "[]", "{", "\"text\"", "{}"})
    void refusesABodyThatIsNoJob(String body) {
        respond(JOB_PATH, 200, JSON, body);

        assertThatThrownBy(() -> client.findJob(JOB, VIDEO)).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    @ParameterizedTest(name = "{2}")
    @MethodSource
    void refusesTheStateOfAnythingElse(String jobId, String videoId, String description) {
        respond(JOB_PATH, 200, JSON, "{\"jobId\":" + jobId + ",\"videoId\":" + videoId
                + ",\"status\":\"RUNNING\",\"hasThumbnail\":true}");

        assertThatThrownBy(() -> client.findJob(JOB, VIDEO)).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    static Stream<Arguments> refusesTheStateOfAnythingElse() {
        String job = "\"" + JOB + "\"";
        String video = "\"" + VIDEO + "\"";
        String other = "\"" + UUID.randomUUID() + "\"";
        return Stream.of(
                Arguments.of(other, video, "another job"),
                Arguments.of(job, other, "a job of another video"),
                Arguments.of(video, job, "the two ids exchanged"),
                Arguments.of("null", video, "no job id"),
                Arguments.of(job, "null", "no video id"),
                Arguments.of("\"x\"", video, "a job id that is no UUID"));
    }

    // --- The thumbnail --------------------------------------------------------------------------

    @Test
    void fetchesTheThumbnail() {
        server.expect(requestTo(BASE_URL + THUMBNAIL_PATH))
                .andExpect(header("Accept", "image/jpeg, application/problem+json"))
                .andRespond(withStatus(HttpStatus.OK).header("Content-Type", JPEG).body(PICTURE));

        assertThat(client.fetchThumbnail(JOB)).hasValue(PICTURE);
        server.verify();
    }

    /** The picture was removed between the two questions. */
    @Test
    void aThumbnailThatHasDisappearedIsNoFailure(CapturedOutput output) {
        respond(JOB_PATH, 200, JSON, job("\"status\":\"RUNNING\",\"hasThumbnail\":true"));
        respond(THUMBNAIL_PATH, 404, PROBLEM, problem("THUMBNAIL_NOT_AVAILABLE"));

        assertThat(client.findJob(JOB, VIDEO).hasThumbnail()).isTrue();
        assertThat(client.fetchThumbnail(JOB)).isEmpty();
        assertThat(LogEvents.of(output).from(AiServiceHttp.class)).isEmpty();
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"image/png", "image/*", "*/*", "application/json", "text/html", ""})
    void refusesAThumbnailOfAnotherType(String contentType) {
        respond(THUMBNAIL_PATH, 200, contentType, PICTURE);

        assertThatThrownBy(() -> client.fetchThumbnail(JOB))
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage("Invalid AI service response: content type is not JPEG.");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"", "<html>" + MARKER + "</html>"})
    void refusesContentThatOnlyClaimsToBeAJpeg(String content) {
        respond(THUMBNAIL_PATH, 200, JPEG, content);

        assertThatThrownBy(() -> client.fetchThumbnail(JOB))
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage("Invalid AI service response: the picture does not begin and end like a JPEG.");
    }

    // --- Rules for both -------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource
    void anUnknownJobIsReportedAsSuch(Question question) {
        respond(question.path, 404, PROBLEM, problem("JOB_NOT_FOUND"));

        assertThatThrownBy(() -> question.ask(client))
                .isInstanceOf(AiServiceJobUnknownException.class)
                .hasMessage("AI service does not know the job.");
    }

    @ParameterizedTest(name = "[{index}] {0}, {1}")
    @MethodSource
    void any404WithoutAKnownCodeIsNeitherAnUnknownJobNorAMissingThumbnail(
            Question question, String contentType, String body) {
        respond(question.path, 404, contentType, body);

        assertThatThrownBy(() -> question.ask(client)).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    static Stream<Arguments>
            any404WithoutAKnownCodeIsNeitherAnUnknownJobNorAMissingThumbnail() {
        return Stream.of(Question.values()).flatMap(question -> Stream.of(
                Arguments.of(question, PROBLEM, problem("NOT_FOUND")),
                Arguments.of(question, PROBLEM, problem("job_not_found")),
                Arguments.of(question, PROBLEM, "{\"status\":404}"),
                Arguments.of(question, PROBLEM, "{\"code\":\"NOT_FOUND\",\"code\":\"JOB_NOT_FOUND\"}"),
                Arguments.of(question, PROBLEM, "{\"code\":\"NOT_FOUND\",\"code\":\"THUMBNAIL_NOT_AVAILABLE\"}"),
                Arguments.of(question, PROBLEM, "null"),
                Arguments.of(question, PROBLEM, "{"),
                Arguments.of(question, JSON, problem("JOB_NOT_FOUND")),
                Arguments.of(question, "text/html", "<html></html>")));
    }

    /** Only the question for a thumbnail can have this answer. */
    @Test
    void aStateThatAnswersLikeAThumbnailIsInvalid() {
        respond(JOB_PATH, 404, PROBLEM, problem("THUMBNAIL_NOT_AVAILABLE"));

        assertThatThrownBy(() -> client.findJob(JOB, VIDEO)).isInstanceOf(AiServiceInvalidResponseException.class);
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {500, 502, 503, 504})
    void aServerErrorIsATemporaryProblem(int status) {
        for (Question question : Question.values()) {
            server.reset();
            respond(question.path, status, PROBLEM, problem("DATABASE_UNAVAILABLE"));

            assertThatThrownBy(() -> question.ask(client))
                    .isInstanceOf(AiServiceUnavailableException.class)
                    .hasMessage("AI service returned HTTP " + status + ".");
        }
    }

    @ParameterizedTest(name = "HTTP {0}")
    @ValueSource(ints = {201, 202, 204, 206, 302, 304, 400, 401, 409, 410, 429})
    void anyOtherStatusIsInvalid(int status) {
        for (Question question : Question.values()) {
            server.reset();
            respond(question.path, status, JPEG, PICTURE);

            assertThatThrownBy(() -> question.ask(client))
                    .isInstanceOf(AiServiceInvalidResponseException.class)
                    .hasMessage("Invalid AI service response: unexpected HTTP " + status + ".");
        }
    }

    /**
     * Spring's metrics keep one entry for each address. With the job's id in it, every job would add
     * one, until no further address is measured, not even that of the health check.
     */
    @ParameterizedTest
    @EnumSource
    void theIdOfAJobIsNoPartOfWhatIsMeasured(Question question) {
        List<String> measuredAddresses = new ArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new ObservationHandler<ClientRequestObservationContext>() {
            @Override
            public void onStop(ClientRequestObservationContext request) {
                measuredAddresses.add(request.getUriTemplate());
            }

            @Override
            public boolean supportsContext(Observation.Context context) {
                return context instanceof ClientRequestObservationContext;
            }
        });
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL).observationRegistry(registry);
        server = MockRestServiceServer.bindTo(builder).build();
        respond(question.path, 503, PROBLEM, problem("DATABASE_UNAVAILABLE"));

        assertThatThrownBy(() -> question.ask(new HttpAiServiceJobClient(new AiServiceHttp(builder.build()))))
                .isInstanceOf(AiServiceUnavailableException.class);

        assertThat(measuredAddresses).singleElement().asString()
                .contains("/v1/index-jobs/{jobId}").doesNotContain(JOB.toString());
    }

    // --- Privacy --------------------------------------------------------------------------------

    @ParameterizedTest(name = "[{index}] {0}, HTTP {1}, {2}")
    @MethodSource
    void aFailureIsLoggedOnceAndRepeatsNothingOfTheAnswer(
            Question question, int status, String contentType, String body, CapturedOutput output) {
        respond(question.path, status, contentType, body);

        assertThatThrownBy(() -> question.ask(client))
                .isInstanceOf(AiServiceException.class)
                .hasMessageNotContaining(MARKER)
                .hasNoCause();

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.from(AiServiceHttp.class)).singleElement().satisfies(event -> {
            assertThat(event.level()).isEqualTo("WARN");
            assertThat(event.message()).startsWith("AI service call " + question.path + " failed: ");
        });
        assertThat(logs.text()).doesNotContain(MARKER).doesNotContain("ai-service.test");
    }

    static Stream<Arguments> aFailureIsLoggedOnceAndRepeatsNothingOfTheAnswer() {
        return Stream.of(
                Arguments.of(Question.STATE, 200, JSON, job("\"status\":\"" + MARKER + "\"")),
                Arguments.of(Question.STATE, 200, JSON, "{\"jobId\":\"" + MARKER + "\"}"),
                Arguments.of(Question.STATE, 200, JSON, "{\"" + MARKER + "\":1,\"" + MARKER + "\":2}"),
                Arguments.of(Question.STATE, 200, "text/" + MARKER, "{}"),
                Arguments.of(Question.STATE, 200, MARKER, "{}"),
                Arguments.of(Question.STATE, 404, PROBLEM, problem(MARKER)),
                Arguments.of(Question.THUMBNAIL, 200, JPEG, MARKER),
                Arguments.of(Question.THUMBNAIL, 404, PROBLEM, problem("JOB_NOT_FOUND")),
                Arguments.of(Question.THUMBNAIL, 503, PROBLEM, problem(MARKER)));
    }

    /** The texts come from another service, and a job can end up in any log line. */
    @Test
    void theTextOfAJobLeavesOutTheTextsOfTheOtherService() {
        respond(JOB_PATH, 200, JSON, job("\"status\":\"FAILED\",\"hasThumbnail\":false,\"currentStep\":\"" + MARKER
                + "\",\"error\":\"" + MARKER + "\""));

        AiServiceJob job = client.findJob(JOB, VIDEO);

        assertThat(job.error()).isEqualTo(MARKER);
        assertThat(job.toString()).contains(JOB.toString(), "FAILED").doesNotContain(MARKER);
    }
}
