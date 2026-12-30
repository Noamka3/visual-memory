package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.oneOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.MockMvcHostConfiguration;
import dev.visualmemory.video.application.UploadVideoService;
import dev.visualmemory.video.application.UploadedVideo;
import dev.visualmemory.video.application.VideoFileTooLargeException;
import dev.visualmemory.video.application.VideoStorageException;
import dev.visualmemory.video.application.VideoUploadOutcomeUnknownException;
import dev.visualmemory.video.application.VideoUploadReadException;
import dev.visualmemory.video.application.VideoUploadRejectedException;
import dev.visualmemory.video.application.VideoUploadRejectedException.Reason;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoStatus;
import jakarta.servlet.http.Part;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.coyote.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartHttpServletRequest;
import org.springframework.mock.web.MockPart;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.multipart.MultipartException;

/**
 * The controller and both exception handlers with a mocked {@link UploadVideoService}: request
 * shape, response, stream handling and the mapping of every failure to a problem detail.
 * Multipart parsing and size limits need a real server: see {@code VideoUploadHttpTest}.
 */
@WebMvcTest(VideoUploadController.class)
@Import(MockMvcHostConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class VideoUploadControllerTest {

    private static final String ROUTE = "/api/v1/videos";
    private static final String TITLE = "שלום עולם";
    private static final byte[] CONTENT = "video bytes".getBytes(StandardCharsets.UTF_8);
    /** What every absence check looks for: a leak of any part of MARKER that includes its first word. */
    private static final String MARKER_TOKEN = "MARKER-7f3a";
    /** Put into exception messages and requests; must never appear in a response or a log line. */
    private static final String MARKER = MARKER_TOKEN + " /srv/internal/path password=hunter2";
    private static final UploadedVideo UPLOADED =
            new UploadedVideo(VideoId.newId(), JobId.newId(), VideoStatus.UPLOADED, null);

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private UploadVideoService uploadVideoService;

    @Test
    void answers201WithTheIdsAndTheLocationOfTheNewVideo() throws Exception {
        AtomicReference<byte[]> received = new AtomicReference<>();
        when(uploadVideoService.upload(eq(TITLE), eq("video/mp4"), any(), any())).thenAnswer(invocation -> {
            received.set(invocation.<InputStream>getArgument(2).readAllBytes());
            return UPLOADED;
        });

        mvc.perform(upload(titlePart(TITLE), filePart(CONTENT)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", ROUTE + "/" + UPLOADED.videoId().value()))
                .andExpect(jsonPath("$.videoId").value(UPLOADED.videoId().value().toString()))
                .andExpect(jsonPath("$.jobId").value(UPLOADED.jobId().value().toString()))
                .andExpect(jsonPath("$.status").value("UPLOADED"));

        assertThat(received.get()).isEqualTo(CONTENT);
    }

    @Test
    void closesTheContentStreamAfterSuccessAndAfterFailure() throws Exception {
        FaultyPart file = new FaultyPart(Fault.NONE);
        when(uploadVideoService.upload(anyString(), anyString(), any(), any())).thenReturn(UPLOADED);
        mvc.perform(armed(upload(titlePart(TITLE), file), file)).andExpect(status().isCreated());
        assertThat(file.closed).isTrue();

        FaultyPart failing = new FaultyPart(Fault.NONE);
        when(uploadVideoService.upload(anyString(), anyString(), any(), any()))
                .thenThrow(new VideoStorageException("simulated"));
        mvc.perform(armed(upload(titlePart(TITLE), failing), failing)).andExpect(status().isInternalServerError());
        assertThat(failing.closed).isTrue();
    }

    @Test
    void aCloseFailureAfterASuccessfulUploadStillAnswers201(CapturedOutput output) throws Exception {
        when(uploadVideoService.upload(anyString(), anyString(), any(), any())).thenReturn(UPLOADED);

        FaultyPart file = new FaultyPart(Fault.CLOSE);
        mvc.perform(armed(upload(titlePart(TITLE), file), file))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.videoId").value(UPLOADED.videoId().value().toString()));

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.messages()).contains("closing its temporary file failed");
        assertThat(logs.from(VideoUploadController.class)).singleElement().satisfies(event -> {
            assertThat(event.level()).isEqualTo("WARN");
            assertThat(event.message()).isEqualTo("Upload of video " + UPLOADED.videoId().value()
                    + " succeeded, but closing its temporary file failed: java.io.IOException");
        });
        assertThat(logs.text()).doesNotContain(MARKER_TOKEN);
    }

    @Test
    void anUncheckedCloseFailureAfterASuccessfulUploadStillAnswers201() throws Exception {
        when(uploadVideoService.upload(anyString(), anyString(), any(), any())).thenReturn(UPLOADED);
        FaultyPart file = new FaultyPart(Fault.CLOSE_UNCHECKED);

        mvc.perform(armed(upload(titlePart(TITLE), file), file)).andExpect(status().isCreated());
    }

    /** The upload's own failure decides the answer; the close failure is kept with it, not in its place. */
    @Test
    void aCloseFailureAfterARejectedUploadKeepsTheRejection() throws Exception {
        when(uploadVideoService.upload(anyString(), anyString(), any(), any())).thenThrow(rejected(Reason.EMPTY_FILE));
        FaultyPart file = new FaultyPart(Fault.CLOSE);

        Exception failure = expectProblem(mvc.perform(armed(upload(titlePart(TITLE), file), file)), 400, "EMPTY_FILE")
                .andReturn().getResolvedException();

        assertThat(file.closed).isTrue();
        assertThat(failure.getSuppressed()).singleElement().isInstanceOf(IOException.class);
    }

    @Test
    void aFileThatCannotBeOpenedIsAServerErrorAndTheServiceIsNotCalled() throws Exception {
        FaultyPart unreadable = new FaultyPart(Fault.OPEN);

        expectProblem(mvc.perform(armed(upload(titlePart(TITLE), unreadable), unreadable)), 500, "UPLOAD_FAILED");
        verify(uploadVideoService, never()).upload(any(), any(), any(), any());
    }

    static Stream<Arguments> badShapes() {
        return Stream.of(
                Arguments.of("missing title", new MockPart[] {filePart(CONTENT)}, "MISSING_FIELD"),
                Arguments.of("missing file", new MockPart[] {titlePart(TITLE)}, "MISSING_FIELD"),
                Arguments.of("two titles", new MockPart[] {titlePart("a"), titlePart("b"), filePart(CONTENT)},
                        "DUPLICATE_FIELD"),
                Arguments.of("two files", new MockPart[] {titlePart(TITLE), filePart(CONTENT), filePart(CONTENT)},
                        "DUPLICATE_FIELD"),
                Arguments.of("unexpected part", new MockPart[] {titlePart(TITLE), filePart(CONTENT),
                        new MockPart("extra", "x".getBytes(StandardCharsets.UTF_8))}, "UNEXPECTED_FIELD"),
                Arguments.of("title sent as a file", new MockPart[] {
                        new MockPart("title", "t.txt", TITLE.getBytes(StandardCharsets.UTF_8)), filePart(CONTENT)},
                        "UNEXPECTED_FIELD"),
                Arguments.of("file sent as a text field", new MockPart[] {titlePart(TITLE),
                        new MockPart("file", CONTENT)}, "UNEXPECTED_FIELD"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("badShapes")
    void rejectsARequestWithoutExactlyOneTitleAndOneFile(String name, MockPart[] parts, String code) throws Exception {
        expectProblem(mvc.perform(upload(parts)), 400, code);
        verify(uploadVideoService, never()).upload(any(), any(), any(), any());
    }

    @Test
    void rejectsQueryParametersWithoutLoggingThem(CapturedOutput output) throws Exception {
        MockMultipartHttpServletRequestBuilder request = upload(titlePart(TITLE), filePart(CONTENT));
        request.queryParam("title", MARKER);

        expectProblem(mvc.perform(request), 400, "UNEXPECTED_FIELD");
        verify(uploadVideoService, never()).upload(any(), any(), any(), any());
        assertThat(LogEvents.of(output).text()).doesNotContain(MARKER_TOKEN);
    }

    /**
     * Refused before the controller runs: a mapping that did not declare JSON would store the
     * video first and only fail when writing the answer. The service would succeed if asked.
     */
    @Test
    void aClientThatAcceptsOnlyHtmlGets406AndTheServiceIsNotCalled() throws Exception {
        when(uploadVideoService.upload(anyString(), anyString(), any(), any())).thenReturn(UPLOADED);

        expectProblem(mvc.perform(upload(titlePart(TITLE), filePart(CONTENT)).accept(MediaType.TEXT_HTML)), 406,
                "NOT_ACCEPTABLE");
        verify(uploadVideoService, never()).upload(any(), any(), any(), any());
    }

    @Test
    void aMultipartFailureOnTheServerSideIs500AndNotBlamedOnTheClient() throws Exception {
        when(uploadVideoService.upload(anyString(), anyString(), any(), any()))
                .thenThrow(new MultipartException(MARKER, new FileNotFoundException(MARKER)));
        MockMultipartHttpServletRequestBuilder request = upload(titlePart(TITLE), filePart(CONTENT));
        request.contentType("multipart/form-data; boundary=abc");

        expectProblem(mvc.perform(request), 500, "UPLOAD_FAILED");
    }

    /**
     * When Tomcat could not read the body, Spring still calls the controller and its own
     * {@code getParts()} fails (see the controller's Javadoc). The failure is classified by its
     * cause, not mapped to 400 as a whole: a client-side read failure is 400, an internal one 500.
     */
    @Test
    void aPartsReadFailureCausedByTheClientIs400(CapturedOutput output) throws Exception {
        expectProblem(mvc.perform(post(ROUTE).with(partsFailingWith(new BadRequestException(MARKER)))), 400,
                "MALFORMED_MULTIPART");

        verify(uploadVideoService, never()).upload(any(), any(), any(), any());
        assertThat(LogEvents.of(output).text()).doesNotContain("API request failed");
    }

    @Test
    void aPartsReadFailureInsideTheServerIs500(CapturedOutput output) throws Exception {
        expectProblem(mvc.perform(post(ROUTE).with(partsFailingWith(new FileNotFoundException(MARKER)))), 500,
                "UPLOAD_FAILED");

        verify(uploadVideoService, never()).upload(any(), any(), any(), any());
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.messages()).contains("code=UPLOAD_FAILED");
        assertThat(logs.text()).doesNotContain(MARKER_TOKEN);
    }

    /**
     * A multipart request whose {@code getParts()} fails with the given cause, as Tomcat's does
     * after a read error. MockMvc passes a multipart mock request to the controller as it is.
     */
    private static RequestPostProcessor partsFailingWith(IOException cause) {
        return built -> {
            MockMultipartHttpServletRequest request = new MockMultipartHttpServletRequest(built.getServletContext()) {
                @Override
                public Collection<Part> getParts() throws IOException {
                    throw new IOException("reading the parts failed", cause);
                }
            };
            request.setMethod("POST");
            request.setRequestURI(ROUTE);
            request.setContentType("multipart/form-data; boundary=abc");
            request.addHeader("Host", "localhost");
            return request;
        };
    }

    @Test
    void aRequestThatIsNotMultipartIs415() throws Exception {
        expectProblem(mvc.perform(post(ROUTE).contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"x\"}")),
                415, "UNSUPPORTED_MEDIA_TYPE");
    }

    /** Only the upload controller is loaded here, so POST is the one allowed method; GET is the catalog's. */
    @Test
    void aWrongMethodIs405AndKeepsTheAllowHeader() throws Exception {
        expectProblem(mvc.perform(delete(ROUTE)), 405, "METHOD_NOT_ALLOWED")
                .andExpect(header().string("Allow", "POST"));
    }

    @Test
    void anUnknownPathIs404WithoutEchoingThePath() throws Exception {
        expectProblem(mvc.perform(get("/api/v1/" + MARKER_TOKEN)), 404, "NOT_FOUND")
                .andExpect(jsonPath("$.instance").value("about:blank"));
    }

    static Stream<Arguments> serviceFailures() {
        return Stream.of(
                Arguments.of(rejected(Reason.INVALID_TITLE), 400, "INVALID_TITLE"),
                Arguments.of(rejected(Reason.EMPTY_FILE), 400, "EMPTY_FILE"),
                Arguments.of(rejected(Reason.UNSUPPORTED_CONTENT_TYPE), 415, "UNSUPPORTED_CONTENT_TYPE"),
                Arguments.of(rejected(Reason.UNRECOGNIZED_CONTENT), 415, "UNRECOGNIZED_CONTENT"),
                Arguments.of(rejected(Reason.CONTENT_TYPE_MISMATCH), 400, "CONTENT_TYPE_MISMATCH"),
                Arguments.of(new VideoFileTooLargeException(10), 413, "UPLOAD_TOO_LARGE"),
                Arguments.of(new VideoUploadReadException(MARKER, new IOException(MARKER)), 500, "UPLOAD_FAILED"),
                Arguments.of(new VideoStorageException(MARKER, new IOException(MARKER)), 500, "STORAGE_FAILED"),
                Arguments.of(new CannotCreateTransactionException(MARKER, new SQLTransientConnectionException(MARKER)), 503,
                        "DATABASE_UNAVAILABLE"),
                Arguments.of(new JpaSystemException(new RuntimeException(MARKER, new SQLException(MARKER, "57P01"))), 503,
                        "DATABASE_UNAVAILABLE"),
                Arguments.of(new CannotCreateTransactionException(MARKER, new IllegalStateException(MARKER)), 500,
                        "DATABASE_FAILED"),
                Arguments.of(new DataAccessResourceFailureException(MARKER), 503, "DATABASE_UNAVAILABLE"),
                Arguments.of(new DataIntegrityViolationException(MARKER), 500, "DATABASE_FAILED"),
                Arguments.of(new TransactionSystemException(MARKER), 500, "DATABASE_FAILED"),
                Arguments.of(new IllegalStateException(MARKER), 500, "INTERNAL_ERROR"));
    }

    @ParameterizedTest(name = "{2}")
    @MethodSource("serviceFailures")
    void mapsEveryServiceFailureToAProblemWithoutInternalDetails(RuntimeException failure, int status, String code,
            CapturedOutput output) throws Exception {
        when(uploadVideoService.upload(anyString(), anyString(), any(), any())).thenThrow(failure);

        expectProblem(mvc.perform(upload(titlePart(TITLE), filePart(CONTENT))), status, code)
                .andExpect(jsonPath("$.instance").value(ROUTE));

        LogEvents logs = LogEvents.of(output);
        if (status >= 500) {
            assertThat(logs.messages())
                    .contains("code=" + code + ", route=/api/v1/videos, exceptions=" + failure.getClass().getName());
        }
        assertThat(logs.text()).doesNotContain(MARKER_TOKEN).doesNotContain(TITLE);
    }

    @Test
    void anUnknownOutcomeGivesTheVideoIdAndClaimsNeitherFailureNorRetry() throws Exception {
        VideoId videoId = VideoId.newId();
        when(uploadVideoService.upload(anyString(), anyString(), any(), any()))
                .thenThrow(new VideoUploadOutcomeUnknownException(videoId, new TransactionSystemException(MARKER)));

        String body = expectProblem(mvc.perform(upload(titlePart(TITLE), filePart(CONTENT))), 500,
                "UPLOAD_OUTCOME_UNKNOWN")
                .andExpect(jsonPath("$.videoId").value(videoId.value().toString()))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(body.toLowerCase()).contains("may have been saved")
                .doesNotContain("not saved").doesNotContain("retry").doesNotContain("try again");
    }

    /**
     * A commit that failed because the connection was lost is still an unknown outcome: the
     * connection error inside it must not turn the answer into a retryable 503.
     */
    @Test
    void anUnknownOutcomeCausedByALostConnectionIsNotReportedAsUnavailable(CapturedOutput output) throws Exception {
        VideoId videoId = VideoId.newId();
        when(uploadVideoService.upload(anyString(), anyString(), any(), any()))
                .thenThrow(new VideoUploadOutcomeUnknownException(videoId,
                        new TransactionSystemException(MARKER, new SQLException(MARKER, "08006"))));

        expectProblem(mvc.perform(upload(titlePart(TITLE), filePart(CONTENT))), 500, "UPLOAD_OUTCOME_UNKNOWN")
                .andExpect(jsonPath("$.videoId").value(videoId.value().toString()));

        LogEvents logs = LogEvents.of(output);
        assertThat(logs.messages()).contains("code=UPLOAD_OUTCOME_UNKNOWN").contains("sqlState=08006");
        assertThat(logs.text()).doesNotContain("DATABASE_UNAVAILABLE");
    }

    private static VideoUploadRejectedException rejected(Reason reason) {
        return new VideoUploadRejectedException(reason, MARKER);
    }

    /**
     * Status, problem content type, stable code, the code's fixed text, an instance that is the
     * upload route or {@code about:blank}, and nothing internal in the body.
     */
    private static ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status))
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_PROBLEM_JSON_VALUE))
                .andExpect(jsonPath("$.status").value(status))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").value(ProblemTexts.ofUpload(code)))
                .andExpect(jsonPath("$.instance").value(oneOf("about:blank", ROUTE)));
        String body = result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain(MARKER_TOKEN).doesNotContain("Exception").doesNotContain("/srv/");
        return result;
    }

    private static MockMultipartHttpServletRequestBuilder upload(MockPart... parts) {
        return multipart(ROUTE).part(parts);
    }

    private static MockPart titlePart(String title) {
        return new MockPart("title", title.getBytes(StandardCharsets.UTF_8));
    }

    private static MockPart filePart(byte[] content) {
        return new MockPart("file", "a.mp4", content, MediaType.valueOf("video/mp4"));
    }

    /** Arms the part once the request is built: the builder itself reads every part's content. */
    private static MockMultipartHttpServletRequestBuilder armed(MockMultipartHttpServletRequestBuilder request,
            FaultyPart part) {
        request.with(built -> {
            part.armed = true;
            return built;
        });
        return request;
    }

    private enum Fault { NONE, OPEN, CLOSE, CLOSE_UNCHECKED }

    /**
     * A file part that, once armed, records whether the controller closed its stream and can fail
     * to open or to close.
     */
    private static final class FaultyPart extends MockPart {

        private final Fault fault;
        boolean armed;
        boolean closed;

        FaultyPart(Fault fault) {
            super("file", "a.mp4", CONTENT, MediaType.valueOf("video/mp4"));
            this.fault = fault;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            if (!armed) {
                return super.getInputStream();
            }
            if (fault == Fault.OPEN) {
                throw new IOException(MARKER);
            }
            return new ByteArrayInputStream(CONTENT) {
                @Override
                public void close() throws IOException {
                    closed = true;
                    if (fault == Fault.CLOSE) {
                        throw new IOException(MARKER);
                    }
                    if (fault == Fault.CLOSE_UNCHECKED) {
                        throw new IllegalStateException(MARKER);
                    }
                }
            };
        }
    }
}
