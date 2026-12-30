package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.oneOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.ingestion.domain.JobStatus;
import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.MockMvcHostConfiguration;
import dev.visualmemory.video.application.VideoCatalogService;
import dev.visualmemory.video.application.VideoDetails;
import dev.visualmemory.video.application.VideoNotFoundException;
import dev.visualmemory.video.application.VideoPage;
import dev.visualmemory.video.application.VideoPageRequest;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoStatus;
import dev.visualmemory.video.domain.VideoTitle;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.http.MediaType;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The catalog controller and both exception handlers with a mocked {@link VideoCatalogService}:
 * the exact response shape, strict input and the mapping of every failure to a problem detail.
 * The database behaviour is in {@code VideoCatalogServiceIntegrationTest}; real HTTP in
 * {@code VideoCatalogHttpTest}.
 */
@WebMvcTest(VideoCatalogController.class)
@Import(MockMvcHostConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class VideoCatalogControllerTest {

    private static final String LIST = "/api/v1/videos";
    private static final Instant CREATED = Instant.parse("2026-12-22T14:13:40.032851Z");
    private static final String TITLE = "הרצאה 3: רשתות נוירונים 🎬";
    /** What every absence check looks for: a leak of any part of MARKER that includes its first word. */
    private static final String MARKER_TOKEN = "MARKER-3c9e";
    /** Put into exception messages and requests; must never appear in a response or a log line. */
    private static final String MARKER = MARKER_TOKEN + " /srv/internal/path password=hunter2 select * from videos";
    private static final Video VIDEO =
            Video.uploaded(VideoId.newId(), new VideoTitle(TITLE), VideoFormat.WEBM, 571_346_576L, CREATED);
    private static final String DETAILS = LIST + "/" + VIDEO.id().value();

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private VideoCatalogService catalog;

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void listsOnePageWithExactlyTheDocumentedFields() throws Exception {
        when(catalog.list(new VideoPageRequest(0, 20))).thenReturn(new VideoPage(List.of(VIDEO), new VideoPageRequest(0, 20), 41));

        String body = mvc.perform(get(LIST))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode page = json.readTree(body);
        assertThat(page.propertyNames()).containsExactly("items", "page", "size", "totalItems", "totalPages");
        assertThat(page.get("page").asInt()).isZero();
        assertThat(page.get("size").asInt()).isEqualTo(20);
        assertThat(page.get("totalItems").asLong()).isEqualTo(41);
        assertThat(page.get("totalPages").asLong()).isEqualTo(3);
        JsonNode item = page.get("items").get(0);
        assertThat(item.propertyNames()).containsExactly(
                "videoId", "title", "status", "contentType", "sizeBytes", "durationMs", "createdAt", "folderId");
        assertThat(item.get("videoId").asString()).isEqualTo(VIDEO.id().value().toString());
        assertThat(item.get("title").asString()).isEqualTo(TITLE);
        assertThat(item.get("status").asString()).isEqualTo("UPLOADED");
        assertThat(item.get("contentType").asString()).isEqualTo("video/webm");
        assertThat(item.get("sizeBytes").asLong()).isEqualTo(571_346_576L);
        assertThat(item.get("durationMs").isNull()).as("an unknown duration is present as null").isTrue();
        assertThat(item.get("createdAt").asString()).isEqualTo("2026-12-22T14:13:40.032851Z");
        assertNoInternalValues(body);
    }

    @Test
    void anEmptyCatalogIsAnEmptyPageNotAnError() throws Exception {
        when(catalog.list(any())).thenReturn(new VideoPage(List.of(), new VideoPageRequest(0, 20), 0));

        mvc.perform(get(LIST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalItems").value(0))
                .andExpect(jsonPath("$.totalPages").value(0));
    }

    @ParameterizedTest
    @CsvSource({"page=3, 3, 20", "size=100, 0, 100", "page=2&size=50, 2, 50", "size=1&page=10000, 10000, 1"})
    void passesTheRequestedPageToTheService(String query, int page, int size) throws Exception {
        when(catalog.list(any())).thenReturn(new VideoPage(List.of(), new VideoPageRequest(page, size), 0));

        mvc.perform(get(URI.create(LIST + "?" + query)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(page))
                .andExpect(jsonPath("$.size").value(size));

        verify(catalog).list(new VideoPageRequest(page, size));
    }

    @Test
    void aKnownDurationIsANumber() throws Exception {
        Video measured = new Video(VIDEO.id(), VIDEO.title(), VIDEO.storageKey(), VIDEO.format(), VIDEO.sizeBytes(),
                125_000L, VideoStatus.UPLOADED, CREATED, null);
        when(catalog.list(any())).thenReturn(new VideoPage(List.of(measured), new VideoPageRequest(0, 20), 1));

        mvc.perform(get(LIST)).andExpect(jsonPath("$.items[0].durationMs").value(125_000));
    }

    @Test
    void aForeignHostNameNeverReachesTheCatalog() throws Exception {
        mvc.perform(get(DETAILS).header("Host", "evil.example")).andExpect(status().isBadRequest());

        verifyNoInteractions(catalog);
    }

    @Test
    void showsAVideoWithItsPlaybackUrlAndOnlyTheIdAndStatusOfItsLatestJob() throws Exception {
        IngestionJob job = new IngestionJob(JobId.newId(), VIDEO.id(), JobStatus.FAILED, 7, null, MARKER,
                CREATED.plusSeconds(5), CREATED, CREATED.plusSeconds(9));
        when(catalog.details(VIDEO.id())).thenReturn(new VideoDetails(VIDEO, job));

        String body = mvc.perform(get(DETAILS).header("Host", "127.0.0.1:9").header("X-Forwarded-Host", "evil.example")
                        .header("X-Forwarded-Proto", "https").header("X-Forwarded-Prefix", "/evil"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_JSON_VALUE))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode details = json.readTree(body);
        assertThat(details.propertyNames()).containsExactly("videoId", "title", "status", "contentType", "sizeBytes",
                "durationMs", "createdAt", "folderId", "playbackUrl", "latestJob");
        assertThat(details.get("videoId").asString()).isEqualTo(VIDEO.id().value().toString());
        assertThat(details.get("title").asString()).isEqualTo(TITLE);
        assertThat(details.get("playbackUrl").asString())
                .as("relative, and never built from request headers")
                .isEqualTo("/api/v1/videos/" + VIDEO.id().value() + "/content");
        assertThat(details.get("latestJob").propertyNames()).containsExactly("jobId", "status");
        assertThat(details.get("latestJob").get("jobId").asString()).isEqualTo(job.id().value().toString());
        assertThat(details.get("latestJob").get("status").asString()).isEqualTo("FAILED");
        assertThat(body).doesNotContain("evil").doesNotContain(MARKER_TOKEN);
        assertNoInternalValues(body);
    }

    @Test
    void aVideoWithoutAJobHasANullLatestJob() throws Exception {
        when(catalog.details(VIDEO.id())).thenReturn(new VideoDetails(VIDEO, null));

        String body = mvc.perform(get(DETAILS)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        JsonNode details = json.readTree(body);
        assertThat(details.has("latestJob")).isTrue();
        assertThat(details.get("latestJob").isNull()).isTrue();
    }

    @Test
    void anUpperCaseIdFindsTheSameVideo() throws Exception {
        when(catalog.details(VIDEO.id())).thenReturn(new VideoDetails(VIDEO, null));

        mvc.perform(get(LIST + "/" + VIDEO.id().value().toString().toUpperCase()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.videoId").value(VIDEO.id().value().toString()));
    }

    @ParameterizedTest
    @CsvSource({
            "page=-1, INVALID_PAGINATION", "size=0, INVALID_PAGINATION", "size=101, INVALID_PAGINATION",
            "page=1&page=1, INVALID_PAGINATION", "page=99999999999999999999, INVALID_PAGINATION",
            "page=2147483648, INVALID_PAGINATION", "page=101&size=100, INVALID_PAGINATION", "page=%31, INVALID_PAGINATION",
            "page=, INVALID_PAGINATION", "page=abc, INVALID_PAGINATION",
            "limit=5, UNEXPECTED_PARAMETER", "%70age=1, UNEXPECTED_PARAMETER", "page=1&sort=title, UNEXPECTED_PARAMETER",
            "name=" + MARKER_TOKEN + ", UNEXPECTED_PARAMETER", "title=%00" + MARKER_TOKEN + ", INVALID_TITLE_SEARCH"})
    void rejectsABadListRequestBeforeTheServiceIsAsked(String query, String code, CapturedOutput output) throws Exception {
        expectProblem(mvc.perform(get(URI.create(LIST + "?" + query))), 400, code)
                .andExpect(jsonPath("$.instance").value(LIST));

        verifyNoInteractions(catalog);
        assertThat(LogEvents.of(output).text()).doesNotContain(MARKER_TOKEN);
    }

    @ParameterizedTest
    @CsvSource({
            "abc, INVALID_VIDEO_ID", "1-1-1-1-1, INVALID_VIDEO_ID", "a4dd640f70f64ee6a8451c196c78da5d, INVALID_VIDEO_ID",
            "a4dd640f-70f6-4ee6-a845-1c196c78da5, INVALID_VIDEO_ID", MARKER_TOKEN + ", INVALID_VIDEO_ID",
            "a4dd640f-70f6-4ee6-a845-1c196c78da5d?page=1, UNEXPECTED_PARAMETER",
            "abc?x=" + MARKER_TOKEN + ", UNEXPECTED_PARAMETER"})
    void rejectsABadDetailsRequestBeforeTheServiceIsAsked(String idAndQuery, String code, CapturedOutput output)
            throws Exception {
        expectProblem(mvc.perform(get(URI.create(LIST + "/" + idAndQuery))), 400, code)
                .andExpect(jsonPath("$.instance").value("about:blank"));

        verifyNoInteractions(catalog);
        assertThat(LogEvents.of(output).text()).doesNotContain(MARKER_TOKEN);
    }

    @Test
    void aValidIdThatDoesNotExistIs404AndDiffersFromAnInvalidId() throws Exception {
        when(catalog.details(any())).thenThrow(new VideoNotFoundException());

        expectProblem(mvc.perform(get(DETAILS)), 404, "VIDEO_NOT_FOUND")
                .andExpect(jsonPath("$.detail").value("No video exists with this id."))
                .andExpect(jsonPath("$.instance").value("about:blank"));
    }

    static Stream<Arguments> databaseFailures() {
        SQLException connectionLost = new SQLException(MARKER, "08006");
        return Stream.of(
                Arguments.of(new CannotCreateTransactionException(MARKER, new SQLTransientConnectionException(MARKER)), 503,
                        "DATABASE_UNAVAILABLE"),
                Arguments.of(new CannotCreateTransactionException(MARKER, new IllegalStateException(MARKER)), 500,
                        "DATABASE_FAILED"),
                Arguments.of(new CannotCreateTransactionException(MARKER), 500, "DATABASE_FAILED"),
                Arguments.of(new DataAccessResourceFailureException(MARKER), 503, "DATABASE_UNAVAILABLE"),
                Arguments.of(new JpaSystemException(new RuntimeException(MARKER, new SQLException(MARKER, "57P01"))), 503,
                        "DATABASE_UNAVAILABLE"),
                Arguments.of(new TransactionSystemException(MARKER, connectionLost), 503, "DATABASE_UNAVAILABLE"),
                Arguments.of(new TransactionSystemException(MARKER), 500, "DATABASE_FAILED"),
                Arguments.of(new DataIntegrityViolationException(MARKER), 500, "DATABASE_FAILED"),
                Arguments.of(new JpaSystemException(new RuntimeException(MARKER, new SQLException(MARKER, "42P01"))), 500,
                        "DATABASE_FAILED"),
                Arguments.of(new InvalidDataAccessApiUsageException(MARKER, new IllegalStateException(MARKER)), 500,
                        "DATABASE_FAILED"),
                Arguments.of(new IllegalStateException(MARKER), 500, "INTERNAL_ERROR"),
                Arguments.of(new IllegalArgumentException(MARKER), 500, "INTERNAL_ERROR"));
    }

    @ParameterizedTest
    @MethodSource("databaseFailures")
    void mapsAListFailureWithoutLeakingIt(RuntimeException failure, int status, String code, CapturedOutput output)
            throws Exception {
        when(catalog.list(any())).thenThrow(failure);

        expectProblem(mvc.perform(get(LIST)), status, code).andExpect(jsonPath("$.instance").value(LIST));

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.messages())
                .contains("code=" + code + ", route=/api/v1/videos, exceptions=" + failure.getClass().getName());
        assertThat(logs.text()).doesNotContain(MARKER_TOKEN).doesNotContain("hunter2");
    }

    @ParameterizedTest
    @MethodSource("databaseFailures")
    void mapsADetailsFailureWithoutLeakingIt(RuntimeException failure, int status, String code, CapturedOutput output)
            throws Exception {
        when(catalog.details(any())).thenThrow(failure);

        expectProblem(mvc.perform(get(DETAILS)), status, code);

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.messages())
                .contains("code=" + code + ", route=/api/v1/videos/{id}, exceptions=" + failure.getClass().getName());
        assertThat(logs.text()).doesNotContain(MARKER_TOKEN).doesNotContain("hunter2")
                .doesNotContain(VIDEO.id().value().toString());
    }

    @Test
    void theTwoStatusesHaveDifferentFixedTexts() throws Exception {
        when(catalog.list(any())).thenThrow(new DataAccessResourceFailureException(MARKER));
        mvc.perform(get(LIST)).andExpect(jsonPath("$.detail").value("The service is temporarily unavailable."));

        when(catalog.details(any())).thenThrow(new DataIntegrityViolationException(MARKER));
        mvc.perform(get(DETAILS)).andExpect(jsonPath("$.detail").value("The request could not be completed."));
    }

    @Test
    void clientErrorsAreNotLoggedAsErrors(CapturedOutput output) throws Exception {
        when(catalog.details(any())).thenThrow(new VideoNotFoundException());

        mvc.perform(get(DETAILS));
        mvc.perform(get(URI.create(LIST + "?size=0")));

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.text()).doesNotContain("API request failed");
        assertThat(logs.atLevel("ERROR")).isEmpty();
        assertThat(logs.otherLines()).noneMatch(line -> line.contains("ERROR"));
    }

    @Test
    void otherMethodsOnAVideoAre405WithTheAllowedOnes() throws Exception {
        for (ResultActions result : List.of(mvc.perform(post(DETAILS)), mvc.perform(put(DETAILS)))) {
            expectProblem(result, 405, "METHOD_NOT_ALLOWED");
            String allow = result.andReturn().getResponse().getHeader("Allow");
            assertThat(allow).contains("GET").doesNotContain("PUT").doesNotContain("POST");
        }
        verifyNoInteractions(catalog);
    }

    @Test
    void aClientThatAcceptsOnlyHtmlGets406() throws Exception {
        expectProblem(mvc.perform(get(LIST).accept(MediaType.TEXT_HTML)), 406, "NOT_ACCEPTABLE");
        expectProblem(mvc.perform(get(DETAILS).accept(MediaType.TEXT_HTML)), 406, "NOT_ACCEPTABLE");
        verifyNoInteractions(catalog);
    }

    /** Only the catalog controller is loaded here; the content route is covered by VideoContentHttpTest. */
    @Test
    void aTrailingSlashOrADeeperPathIsNotARoute() throws Exception {
        expectProblem(mvc.perform(get(DETAILS + "/")), 404, "NOT_FOUND");
        expectProblem(mvc.perform(get(DETAILS + "/no-such-route")), 404, "NOT_FOUND");
        expectProblem(mvc.perform(get(DETAILS + "/jobs")), 404, "NOT_FOUND");
        verifyNoInteractions(catalog);
    }

    /**
     * Status, problem content type, stable code, the code's fixed text, an instance that is the
     * list route or {@code about:blank}, and nothing internal in the body.
     */
    private static ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status))
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_PROBLEM_JSON_VALUE))
                .andExpect(jsonPath("$.status").value(status))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").value(ProblemTexts.ofCatalogAndContent(code)))
                .andExpect(jsonPath("$.instance").value(oneOf("about:blank", LIST)));
        String body = result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain(MARKER_TOKEN).doesNotContain("Exception").doesNotContain("/srv/")
                .doesNotContain("select").doesNotContain("hunter2").doesNotContain(VIDEO.id().value().toString());
        return result;
    }

    /** Nothing that says where or how a video is stored, and none of the job's internals. */
    private static void assertNoInternalValues(String body) {
        assertThat(body).doesNotContain("storage").doesNotContain(VIDEO.storageKey().value())
                .doesNotContain(".webm").doesNotContain(".mp4").doesNotContain("lastError").doesNotContain("submitAttempts")
                .doesNotContain("nextAttemptAt").doesNotContain("submittedAt").doesNotContain("updatedAt");
    }
}
