package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.infrastructure.VideoStorageProperties;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.apache.coyote.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The upload endpoint over real HTTP through embedded Tomcat, an isolated PostgreSQL
 * (Testcontainers) and a temporary storage directory: what MockMvc cannot show (multipart
 * parsing, size limits, malformed bodies, a client that disconnects).
 *
 * <p>Limits here: file 1 MiB, whole request 2 MiB (file + 1 MiB, see VideoUploadConfiguration),
 * Tomcat form POST 64 KB. Each limit test is built so that only one limit can be the cause, with a
 * control just under it that gets past parsing.
 *
 * <p>After every rejected upload: no new rows, no files in {@code videos/} or {@code .incoming/},
 * and no multipart temporary file left in Tomcat's temporary directory.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.video-upload.max-size=1MB",
        "server.tomcat.max-http-form-post-size=64KB"})
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class,
        VideoUploadHttpTest.FinishedRequests.class, VideoUploadHttpTest.RecordedReadError.class})
@ExtendWith(OutputCaptureExtension.class)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class VideoUploadHttpTest {

    private static final int MIB = 1024 * 1024;
    /** File limit + 1 MiB, as VideoUploadConfiguration derives it from the 1 MB upload limit. */
    private static final int REQUEST_LIMIT = 2 * MIB;
    private static final byte[] MP4_HEADER =
            HexFormat.of().parseHex("00000020667479706973" + "6f6d0000020069736f6d69736f32617663316d703431");
    private static final byte[] WEBM_HEADER = HexFormat.of().parseHex("1a45dfa39f42868101" + "42f7810142f2810442f38108"
            + "4282847765626d4287810242858102");
    private static final String TITLE = "הרצאה על רשתות נוירונים";
    /** Sent in requests that must be rejected; must never appear in a response body or a log line. */
    private static final String MARKER = "MARKER-91be";
    private static final Duration WAIT = Duration.ofSeconds(5);

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private VideoStorageProperties storage;

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private FinishedRequests finishedRequests;

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ObjectMapper json = new ObjectMapper();

    private String lastProblem;
    private long videoRows;
    private long jobRows;
    private long storedFiles;

    @BeforeEach
    void recordState() throws IOException {
        videoRows = count("videos");
        jobRows = count("ingestion_jobs");
        storedFiles = files(storage.root().resolve("videos"));
    }

    @Nested
    class Accepted {

        @Test
        void storesAnMp4AndCreatesBothRows() throws Exception {
            byte[] content = video(MP4_HEADER, 4096);

            HttpResponse<String> response = post(new MultipartBody().field("title", TITLE)
                    .file("file", "lecture.mp4", "video/mp4", content).build());

            assertThat(response.statusCode()).isEqualTo(201);
            JsonNode body = json.readTree(response.body());
            String videoId = body.get("videoId").asString();
            assertThat(response.headers().firstValue("Location")).contains("/api/v1/videos/" + videoId);
            assertThat(body.get("status").asString()).isEqualTo("UPLOADED");

            Map<String, Object> video = jdbc.queryForMap(
                    "select title, storage_key, content_type, size_bytes from videos where id = ?", UUID.fromString(videoId));
            assertThat(video.get("title")).isEqualTo(TITLE);
            assertThat(video.get("content_type")).isEqualTo("video/mp4");
            assertThat(video.get("size_bytes")).isEqualTo((long) content.length);
            assertThat(Files.readAllBytes(storage.root().resolve((String) video.get("storage_key")))).isEqualTo(content);

            Map<String, Object> job = jdbc.queryForMap(
                    "select video_id, status from ingestion_jobs where id = ?", UUID.fromString(body.get("jobId").asString()));
            assertThat(job.get("video_id")).isEqualTo(UUID.fromString(videoId));
            assertThat(job.get("status")).isEqualTo("PENDING");
            assertNoTemporaryFiles();
        }

        @Test
        void storesAWebm() throws Exception {
            HttpResponse<String> response = post(new MultipartBody().field("title", "WebM")
                    .file("file", "clip.webm", "video/webm", video(WEBM_HEADER, 2048)).build());

            assertThat(response.statusCode()).isEqualTo(201);
            String videoId = json.readTree(response.body()).get("videoId").asString();
            assertThat(jdbc.queryForObject("select content_type from videos where id = ?", String.class,
                    UUID.fromString(videoId))).isEqualTo("video/webm");
        }
    }

    /**
     * Each limit alone. The file limit test sends one file just over 1 MiB in a request well under
     * 2 MiB; the request limit test sends parts that are each under 1 MiB and together over 2 MiB;
     * the form POST test sends a text field over 64 KB, far below both other limits.
     */
    @Nested
    class Limits {

        @Test
        void aFileOneByteOverTheLimitIs413() throws Exception {
            expectProblem(post(new MultipartBody().field("title", "big")
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, MIB + 1)).build()), 413, "UPLOAD_TOO_LARGE");
            assertRejectedByTheContainer();
            assertNothingStored();
        }

        @Test
        void aFileExactlyAtTheLimitIsAccepted() throws Exception {
            HttpResponse<String> response = post(new MultipartBody().field("title", "limit")
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, MIB)).build());

            assertThat(response.statusCode()).isEqualTo(201);
        }

        @Test
        void aRequestOverTheRequestLimitIs413EvenThoughEveryPartIsUnderTheFileLimit() throws Exception {
            byte[] part = video(MP4_HEADER, 1000 * 1024);
            byte[] body = new MultipartBody().field("title", "parts")
                    .file("file", "a.mp4", "video/mp4", part)
                    .file("file", "b.mp4", "video/mp4", part)
                    .file("file", "c.mp4", "video/mp4", video(MP4_HEADER, 50 * 1024)).build();
            assertThat(body.length).isBetween(REQUEST_LIMIT + 1, REQUEST_LIMIT + 8 * 1024);

            expectProblem(post(body), 413, "UPLOAD_TOO_LARGE");
            assertRejectedByTheContainer();
            assertNothingStored();
        }

        @Test
        void aRequestJustUnderTheRequestLimitGetsPastParsing() throws Exception {
            byte[] part = video(MP4_HEADER, 1000 * 1024);
            byte[] body = new MultipartBody().field("title", "parts")
                    .file("file", "a.mp4", "video/mp4", part)
                    .file("file", "b.mp4", "video/mp4", part).build();
            assertThat(body.length).isBetween(REQUEST_LIMIT - 64 * 1024, REQUEST_LIMIT - 1);

            expectProblem(post(body), 400, "DUPLICATE_FIELD");
            assertNothingStored();
        }

        @Test
        void aTextFieldOverTheFormPostLimitIs413() throws Exception {
            expectProblem(post(new MultipartBody().field("title", "t".repeat(100 * 1024))
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build()), 413, "UPLOAD_TOO_LARGE");
            assertRejectedByTheContainer();
            assertNothingStored();
        }

        @Test
        void moreThanFiftyPartsIs413() throws Exception {
            MultipartBody body = new MultipartBody().field("title", "parts")
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024));
            for (int i = 0; i < 49; i++) {
                body.field("extra" + i, "x");
            }

            expectProblem(post(body.build()), 413, "UPLOAD_TOO_LARGE");
            assertRejectedByTheContainer();
            assertNothingStored();
        }

        @Test
        void aPartHeaderOver512BytesIs413() throws Exception {
            expectProblem(post(new MultipartBody().field("t".repeat(600), "x").field("title", "a")
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build()), 413, "UPLOAD_TOO_LARGE");
            assertRejectedByTheContainer();
            assertNothingStored();
        }

        @Test
        void aTextFieldUnderTheFormPostLimitGetsPastParsing() throws Exception {
            expectProblem(post(new MultipartBody().field("title", "t".repeat(60 * 1024))
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build()), 400, "INVALID_TITLE");
            assertNothingStored();
        }
    }

    @Nested
    class RequestShape {

        @Test
        void duplicateTitles() throws Exception {
            expectProblem(post(new MultipartBody().field("title", "a").field("title", MARKER)
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build()), 400, "DUPLICATE_FIELD");
            assertNothingStored();
        }

        @Test
        void anUnexpectedPart() throws Exception {
            expectProblem(post(new MultipartBody().field("title", "a").field("extra", MARKER)
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build()), 400, "UNEXPECTED_FIELD");
            assertNothingStored();
        }

        @Test
        void aTitleSentAsAFile() throws Exception {
            expectProblem(post(new MultipartBody().file("title", "t.txt", "text/plain", MARKER.getBytes(StandardCharsets.UTF_8))
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build()), 400, "UNEXPECTED_FIELD");
            assertNothingStored();
        }

        @Test
        void aFileSentWithoutAFilename() throws Exception {
            expectProblem(post(new MultipartBody().field("title", "a").field("file", MARKER).build()), 400,
                    "UNEXPECTED_FIELD");
            assertNothingStored();
        }

        @Test
        void aQueryParameter(CapturedOutput output) throws Exception {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/v1/videos?title=" + MARKER))
                    .header("Content-Type", MultipartBody.CONTENT_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new MultipartBody().field("title", "a")
                            .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build())));

            expectProblem(response, 400, "UNEXPECTED_FIELD");
            assertNothingStored();
            assertThat(LogEvents.of(output).text()).doesNotContain(MARKER);
        }

        @Test
        void aPathParameter() throws Exception {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/v1/videos;title=" + MARKER))
                    .header("Content-Type", MultipartBody.CONTENT_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new MultipartBody().field("title", "a")
                            .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build())));

            expectProblem(response, 400, "UNEXPECTED_FIELD");
            assertNothingStored();
        }

        @Test
        void aWrongBoundaryLeavesNoPartsAndIsAMissingField() throws Exception {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/v1/videos"))
                    .header("Content-Type", "multipart/form-data; boundary=other")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new MultipartBody().field("title", "a").build())));

            expectProblem(response, 400, "MISSING_FIELD");
            assertNothingStored();
        }

        @Test
        void aBodyThatIsNotMultipartIs415() throws Exception {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/v1/videos"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"" + MARKER + "\"}")));

            expectProblem(response, 415, "UNSUPPORTED_MEDIA_TYPE");
            assertNothingStored();
        }
    }

    @Nested
    class MalformedMultipart {

        @Test
        void aMultipartContentTypeWithoutABoundaryIs400() throws Exception {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/v1/videos"))
                    .header("Content-Type", "multipart/form-data")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new MultipartBody().field("title", MARKER).build())));

            expectProblem(response, 400, "MALFORMED_MULTIPART");
            assertNothingStored();
        }

        @Test
        void anEmptyQuotedBoundaryIs400() throws Exception {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/v1/videos"))
                    .header("Content-Type", "multipart/form-data; boundary=\"\"")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(new MultipartBody().field("title", MARKER).build())));

            expectProblem(response, 400, "MALFORMED_MULTIPART");
            assertNothingStored();
        }

        @Test
        void aBodyWithoutItsClosingBoundaryIs400() throws Exception {
            expectProblem(post(new MultipartBody().field("title", MARKER)
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).buildWithoutClosingBoundary()), 400,
                    "MALFORMED_MULTIPART");
            assertNothingStored();
        }

        @Test
        void aClientThatDisconnectsMidUploadLeavesNothingBehind(CapturedOutput output) throws Exception {
            int finishedBefore = finishedRequests.count();  // tracked requests only, see FinishedRequests
            byte[] partial = new MultipartBody().field("title", MARKER)
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 64 * 1024)).buildWithoutClosingBoundary();
            try (Socket socket = new Socket("127.0.0.1", port)) {
                OutputStream out = socket.getOutputStream();
                out.write(("POST /api/v1/videos HTTP/1.1\r\nHost: localhost\r\n"
                        + FinishedRequests.HEADER + ": 1\r\n"
                        + "Content-Type: " + MultipartBody.CONTENT_TYPE + "\r\n"
                        + "Content-Length: "  + (partial.length + 100_000) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(partial);
                out.flush();
                socket.shutdownOutput();
            }

            awaitFinishedRequests(finishedBefore + 1);
            assertNothingStored();
            // Classified as the client's fault: not logged as a server error.
            assertThat(LogEvents.of(output).text()).doesNotContain("API request failed").doesNotContain(MARKER);
            HttpResponse<String> next = post(new MultipartBody().field("title", "after")
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build());
            assertThat(next.statusCode()).isEqualTo(201);
        }

        /**
         * Tomcat records the read error on the request and, after the controller's own problem,
         * still forwards to the container error page; the client gets that page's problem.
         */
        @Test
        void anInvalidChunkedBodyIs400AndTheClientGetsAProblem(CapturedOutput output) throws Exception {
            byte[] start = new MultipartBody().field("title", MARKER).buildWithoutClosingBoundary();
            String response = exchange(("POST /api/v1/videos HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "Content-Type: " + MultipartBody.CONTENT_TYPE + "\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + Integer.toHexString(start.length) + "\r\n").getBytes(StandardCharsets.US_ASCII),
                    start, "\r\nzz-not-a-chunk-size\r\n".getBytes(StandardCharsets.US_ASCII));

            assertThat(response).startsWith("HTTP/1.1 400 ");
            assertThat(response).contains("application/problem+json").contains("\"code\":\"BAD_REQUEST\"").contains("about:blank")
                    .doesNotContain(MARKER).doesNotContain("/api/v1/videos\"").doesNotContain("Exception");
            assertNothingStored();
            assertThat(LogEvents.of(output).text()).doesNotContain("API request failed");
        }

        @Test
        void theContainerErrorPageIsAProblemWithoutThePath() throws Exception {
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/error")).GET());

            expectProblem(response, 404, "NOT_FOUND");
            assertThat(json.readTree(response.body()).get("instance").asString()).isEqualTo("about:blank");
            assertThat(response.body()).doesNotContain("/error").doesNotContain("timestamp");

            HttpResponse<String> fromBrowser = send(HttpRequest.newBuilder(uri("/error")).header("Accept", "text/html").GET());
            expectProblem(fromBrowser, 404, "NOT_FOUND");
        }
    }

    /**
     * A failure inside the server while receiving the upload is not the client's fault: Tomcat
     * cannot write the part to its temporary directory, which is answered with 500 and logged.
     * The client-side read failures above are 400 and not logged as server errors.
     */
    @Nested
    class ServerSideFailure {

        /** Spring's own parse fails before a handler is chosen: no route in the problem. */
        @Test
        void anUnwritableTemporaryDirectoryIs500AndNotBlamedOnTheClient(CapturedOutput output) throws Exception {
            HttpResponse<String> response = withReadOnlyTempDir(() -> post(uploadBody()));

            expectInternalReadFailure(response, output);
            assertThat(json.readTree(response.body()).get("instance").asString()).isEqualTo("about:blank");
            assertNothingStored();
        }

        /**
         * The path where Tomcat has already recorded an error on the request, so Spring lets the
         * controller run and its own {@code getParts()} fails (a filter records the error here, as
         * Tomcat does after a client-side read failure). The internal cause still makes it a 500;
         * the route in the problem shows that the controller's mapping answered.
         */
        @Test
        void afterARecordedReadErrorAnInternalFailureIsStill500(CapturedOutput output) throws Exception {
            HttpResponse<String> response = withReadOnlyTempDir(() -> send(HttpRequest.newBuilder(uri("/api/v1/videos"))
                    .header("Content-Type", MultipartBody.CONTENT_TYPE)
                    .header(RecordedReadError.HEADER, "1")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(uploadBody()))));

            expectInternalReadFailure(response, output);
            assertThat(json.readTree(response.body()).get("instance").asString()).isEqualTo("/api/v1/videos");
            assertNothingStored();
        }

        /**
         * The database refuses the insert, and its message quotes the whole row: title and storage
         * key. The log must identify the failure by SQLSTATE and never repeat that message; before
         * {@code hibernate.jdbc.log.errors=false}, Hibernate logged it.
         */
        @Test
        void aRowTheDatabaseRefusesIs500AndTheLogHasItsSqlStateButNotTheRow(CapturedOutput output) throws Exception {
            jdbc.execute("alter table videos add constraint refuse_marker_for_test check (title <> '" + MARKER + "')");
            HttpResponse<String> response;
            try {
                response = post(uploadBody());
            } finally {
                jdbc.execute("alter table videos drop constraint refuse_marker_for_test");
            }

            expectProblem(response, 500, "DATABASE_FAILED");
            assertNothingStored();
            LogEvents logs = LogEvents.of(output);
            assertThat(logs.messages())
                    .contains("API request failed: code=DATABASE_FAILED, route=/api/v1/videos,")
                    .contains("sqlState=23514");
            assertThat(logs.text())
                    .doesNotContain(MARKER).doesNotContain("Failing row").doesNotContain("violates check constraint")
                    .doesNotContain("org.hibernate.orm.jdbc.error").doesNotContain("HHH000247");
            assertThat(post(new MultipartBody().field("title", TITLE)
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build()).statusCode())
                    .as("uploads work again once the constraint is gone").isEqualTo(201);
        }

        private byte[] uploadBody() {
            return new MultipartBody().field("title", MARKER)
                    .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build();
        }

        private void expectInternalReadFailure(HttpResponse<String> response, CapturedOutput output) throws IOException {
            expectProblem(response, 500, "UPLOAD_FAILED");
            assertThat(response.body()).doesNotContain(tomcatTempDir().toString());
            LogEvents logs = LogEvents.of(output);
            assertThat(logs.messages())
                    .contains("code=UPLOAD_FAILED")
                    .contains("java.io.FileNotFoundException");
            assertThat(logs.text())
                    .doesNotContain(MARKER)
                    .doesNotContain(tomcatTempDir().toString());
        }

        /** Runs the request while Tomcat cannot write its temporary files; restores the permissions after. */
        private HttpResponse<String> withReadOnlyTempDir(Request request) throws Exception {
            Path tempDir = tomcatTempDir();
            Set<PosixFilePermission> original = Files.getPosixFilePermissions(tempDir);
            Files.setPosixFilePermissions(tempDir, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                assumeFalse(Files.isWritable(tempDir), "directory permissions are not enforced for this user (root)");
                return request.send();
            } finally {
                Files.setPosixFilePermissions(tempDir, original);
            }
        }
    }

    @FunctionalInterface
    private interface Request {
        HttpResponse<String> send() throws Exception;
    }

    @Test
    void noRejectedValueReachesAResponseOrTheLog(CapturedOutput output) throws Exception {
        HttpResponse<String> response = post(new MultipartBody().field("title", "a").field(MARKER, MARKER)
                .file("file", "a.mp4", "video/mp4", video(MP4_HEADER, 1024)).build());

        expectProblem(response, 400, "UNEXPECTED_FIELD");
        assertNothingStored();
        assertThat(LogEvents.of(output).text()).doesNotContain(MARKER);
    }

    @Test
    void healthProbesAreUnchanged() throws Exception {
        HttpResponse<String> liveness = send(HttpRequest.newBuilder(uri("/actuator/health/liveness")).GET());

        assertThat(liveness.statusCode()).isEqualTo(200);
        assertThat(liveness.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).doesNotContain("problem"));
    }

    private void expectProblem(HttpResponse<String> response, int status, String code) throws IOException {
        lastProblem = response.body();
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
        JsonNode body = json.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("detail").asString()).isEqualTo(ProblemTexts.ofUpload(code));
        assertThat(body.get("instance").asString()).isIn("about:blank", "/api/v1/videos");
        assertThat(response.body()).doesNotContain(MARKER).doesNotContain("Exception").doesNotContain("upload_");
    }

    /**
     * The last problem came from the container's limit, not from the service's own size check:
     * parsing failed before a handler was chosen, so no route matched. The service's 413 carries
     * the upload route.
     */
    private void assertRejectedByTheContainer() throws IOException {
        assertThat(json.readTree(lastProblem).get("instance").asString()).isEqualTo("about:blank");
    }

    private void awaitFinishedRequests(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (finishedRequests.count() < expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(finishedRequests.count()).as("requests finished by the server").isGreaterThanOrEqualTo(expected);
    }

    /** Sends raw bytes on a new connection and returns everything the server answers until it closes. */
    private String exchange(byte[]... parts) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout((int) WAIT.toMillis());
            OutputStream out = socket.getOutputStream();
            for (byte[] part : parts) {
                out.write(part);
            }
            out.flush();
            InputStream in = socket.getInputStream();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** No new rows or stored files, and Tomcat's multipart temporary files are gone. */
    private void assertNothingStored() throws Exception {
        assertNoTemporaryFiles();
        assertThat(count("videos")).isEqualTo(videoRows);
        assertThat(count("ingestion_jobs")).isEqualTo(jobRows);
        assertThat(files(storage.root().resolve("videos"))).isEqualTo(storedFiles);
        assertThat(files(storage.root().resolve(".incoming"))).isZero();
    }

    /** Tomcat deletes the parts when the request ends, which can be just after the response arrives. */
    private void assertNoTemporaryFiles() throws Exception {
        Path tempDir = tomcatTempDir();
        long deadline = System.nanoTime() + WAIT.toNanos();
        long left = uploadTempFiles(tempDir);
        while (left > 0 && System.nanoTime() < deadline) {
            Thread.sleep(50);
            left = uploadTempFiles(tempDir);
        }
        assertThat(left).as("multipart temporary files left behind").isZero();
    }

    private Path tomcatTempDir() {
        return ((File) context.getServletContext().getAttribute(ServletContext.TEMPDIR)).toPath();
    }

    private static long uploadTempFiles(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(path -> path.getFileName().toString().startsWith("upload_")).count();
        }
    }

    private static long files(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.count();
        }
    }

    private long count(String table) {
        return switch (table) {
            case "videos" -> jdbc.queryForObject("select count(*) from videos", Long.class);
            case "ingestion_jobs" -> jdbc.queryForObject("select count(*) from ingestion_jobs", Long.class);
            default -> throw new IllegalArgumentException("unknown table");
        };
    }

    private HttpResponse<String> post(byte[] body) throws Exception {
        return send(HttpRequest.newBuilder(uri("/api/v1/videos"))
                .header("Content-Type", MultipartBody.CONTENT_TYPE)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static byte[] video(byte[] header, int length) {
        byte[] content = new byte[length];
        System.arraycopy(header, 0, content, 0, header.length);
        return content;
    }

    /**
     * Counts finished requests that carry {@link #HEADER}, so a test can wait for the one request it
     * cannot see the end of, and not be satisfied by a late notice from another test's request.
     * Spring Boot registers {@code ServletRequestListener} beans with the embedded server.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class FinishedRequests implements ServletRequestListener {

        static final String HEADER = "X-Test-Tracked";

        private final AtomicInteger finished = new AtomicInteger();

        @Override
        public void requestDestroyed(ServletRequestEvent event) {
            if (event.getServletRequest() instanceof HttpServletRequest request && request.getHeader(HEADER) != null) {
                finished.incrementAndGet();
            }
        }

        int count() {
            return finished.get();
        }
    }

    /**
     * For requests with {@link #HEADER}, records an error on the request the way Tomcat does when
     * it could not read the body ({@code jakarta.servlet.error.exception}). Test-only.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class RecordedReadError implements Filter {

        static final String HEADER = "X-Test-Recorded-Read-Error";

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            if (request instanceof HttpServletRequest http && http.getHeader(HEADER) != null) {
                request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, new BadRequestException("simulated"));
            }
            chain.doFilter(request, response);
        }
    }
}
