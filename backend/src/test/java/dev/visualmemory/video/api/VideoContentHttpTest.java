package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.zaxxer.hikari.HikariDataSource;
import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.application.VideoFileStorage;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.infrastructure.VideoStorageProperties;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code GET} and {@code HEAD /api/v1/videos/{id}/content} over real HTTP: embedded Tomcat on a
 * random port, a throwaway database and the real file storage. Requests are written to a raw
 * socket, so every header is exactly as stated, and bodies are compared byte for byte with the
 * stored file.
 *
 * <p>The storage bean is wrapped ({@link ObservedStorage}) only to count how often a file is
 * opened and to make reading fail on demand; unless a test arms it, files are the real
 * {@link FileSystemResource}s.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.pool-name=video-content-http-test",
        "spring.datasource.hikari.connection-timeout=5000"})
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class, FinishedRequests.class,
        VideoContentHttpTest.ObservedStorage.class})
@ExtendWith(OutputCaptureExtension.class)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class VideoContentHttpTest {

    private static final String VIDEOS = "/api/v1/videos";
    private static final int SIZE = 300_000;
    /** Larger than every buffer between the server and a client that does not read. */
    private static final long LARGE = 256L * 1024 * 1024;
    /** In failure messages and requests; must never reach a response or the log. */
    private static final String MARKER = "MARKER-5d1c";
    private static final Duration WAIT = Duration.ofSeconds(10);

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private VideoStorageProperties storage;

    @Autowired
    private ObservedStorage observed;

    @Autowired
    private FinishedRequests finishedRequests;

    @Autowired
    private DataSource dataSource;

    private final ObjectMapper json = new ObjectMapper();
    private final List<Path> files = new ArrayList<>();
    private byte[] content;
    private UUID video;
    /**
     * Where this test's own output begins. The Spring context starts during the first test of
     * whichever nested class runs first, and its startup lines, among them the storage directory,
     * are captured with that class; the checks read only what the test itself caused.
     */
    private int logStart;

    @BeforeEach
    void storeOneVideo(CapturedOutput output) throws IOException {
        logStart = output.getAll().length();
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
        observed.reset();
        content = new byte[SIZE];
        new Random(42).nextBytes(content);
        video = UUID.randomUUID();
        Files.write(fileOf(video, "mp4"), content);
        insert(video, "video/mp4", "mp4", SIZE);
    }

    @AfterEach
    void removeFiles() throws IOException {
        observed.reset();
        for (Path file : files) {
            Files.deleteIfExists(file);
        }
    }

    @Nested
    class WholeFile {

        @Test
        void aGetWithoutARangeIsTheWholeFileWithItsHeaders() throws Exception {
            Response response = get(contentOf(video));

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.header("Content-Type")).isEqualTo("video/mp4");
            assertThat(response.header("Content-Length")).isEqualTo(String.valueOf(SIZE));
            assertThat(response.header("Accept-Ranges")).isEqualTo("bytes");
            assertThat(response.header("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(response.header("Content-Range")).isNull();
            assertThat(response.header("Transfer-Encoding")).isNull();
            assertThat(response.body()).isEqualTo(content);
        }

        @Test
        void theContentTypeIsTheOneRecordedAtUpload() throws Exception {
            UUID webm = UUID.randomUUID();
            Files.write(fileOf(webm, "webm"), content);
            insert(webm, "video/webm", "webm", SIZE);

            assertThat(get(contentOf(webm)).header("Content-Type")).isEqualTo("video/webm");
            assertThat(head(contentOf(webm)).header("Content-Type")).isEqualTo("video/webm");
        }

        @Test
        void theUrlInTheDetailsIsThisEndpoint() throws Exception {
            Response details = get(VIDEOS + "/" + video);
            String playbackUrl = json.readTree(details.text()).get("playbackUrl").asString();

            assertThat(playbackUrl).isEqualTo(contentOf(video));
            assertThat(get(playbackUrl).body()).isEqualTo(content);
        }

        /**
         * A range this API decides not to serve must give the whole file. Spring MVC handles
         * {@code Range} by itself for a file resource and would answer {@code 206}, a multipart
         * body or {@code 416} here.
         */
        @ParameterizedTest
        @ValueSource(strings = {
                "Range: bytes=0-9,20-29", "Range: bytes=0-9, 20-29", "Range: bytes=0-9,,20-29", "Range: bytes=,0-9, ,20-29,", "Range: bytes=5-,-5", "Range: bytes=0-0,999999999-",
                "Range: items=0-5", "Range: seconds=1-2", "Range: none=0-5", "Range: x=abc",
                "Range: bytes=0-9|If-Range: \"etag\"", "Range: bytes=0-9|If-Range: Wed, 21 Oct 2015 07:28:00 GMT",
                "Range: bytes=999999999-|If-Range: \"etag\"", "Range: bytes=abc|If-Range: \"etag\"",
                "If-Range: \"etag\""})
        void aRangeThatIsNotServedGivesTheWholeFileAndSpringDoesNotApplyItAgain(String headers) throws Exception {
            Response response = get(contentOf(video), headers.split("\\|"));

            assertThat(response.status()).as(headers).isEqualTo(200);
            assertThat(response.header("Content-Type")).isEqualTo("video/mp4");
            assertThat(response.header("Content-Length")).isEqualTo(String.valueOf(SIZE));
            assertThat(response.header("Content-Range")).isNull();
            assertThat(response.header("Accept-Ranges")).isEqualTo("bytes");
            assertThat(response.body()).isEqualTo(content);
        }

        /**
         * The media type is the one recorded at upload and is not negotiated: a request whose
         * {@code Accept} does not list it still gets the video, never {@code 406}. A problem stays
         * problem JSON whatever the client accepts.
         */
        @ParameterizedTest
        @ValueSource(strings = {
                "Accept: */*", "Accept: video/mp4", "Accept: video/webm", "Accept: application/json", "Accept: text/html;q=0.9",
                "Accept: video/webm,video/ogg,video/*;q=0.9,application/ogg;q=0.7,audio/*;q=0.6,*/*;q=0.5"})
        void theAcceptHeaderDoesNotChangeTheResponse(String accept) throws Exception {
            Response whole = get(contentOf(video), accept);
            assertThat(whole.status()).as(accept).isEqualTo(200);
            assertThat(whole.header("Content-Type")).isEqualTo("video/mp4");
            assertThat(whole.body()).isEqualTo(content);

            Response part = get(contentOf(video), accept, "Range: bytes=0-9");
            assertThat(part.status()).as(accept).isEqualTo(206);
            assertThat(part.header("Content-Type")).isEqualTo("video/mp4");
            assertThat(part.body()).isEqualTo(Arrays.copyOfRange(content, 0, 10));

            Response headers = head(contentOf(video), accept);
            assertThat(headers.status()).as(accept).isEqualTo(200);
            assertThat(headers.header("Content-Type")).isEqualTo("video/mp4");

            expectProblem(get(contentOf(UUID.randomUUID()), accept), 404, "VIDEO_NOT_FOUND");
            expectProblem(get(contentOf(video), accept, "Range: bytes=999999999-"), 416, "RANGE_NOT_SATISFIABLE");
            expectProblem(get(contentOf(video), accept, "Range: bytes=10-5"), 400, "INVALID_RANGE");
        }
    }

    @Nested
    class OneRange {

        @ParameterizedTest
        @CsvSource(delimiter = '|', value = {
                "bytes=0-99 | 0 | 99", "bytes=0-0 | 0 | 0", "bytes=1-1 | 1 | 1", "bytes=299999-299999 | 299999 | 299999",
                "bytes=299999- | 299999 | 299999", "bytes=0- | 0 | 299999", "bytes=100- | 100 | 299999",
                "bytes=-1 | 299999 | 299999", "bytes=-100 | 299900 | 299999", "bytes=-300000 | 0 | 299999",
                "bytes=-999999999 | 0 | 299999", "bytes=0-299999 | 0 | 299999", "bytes=0-300000 | 0 | 299999",
                "bytes=250000-999999999 | 250000 | 299999", "bytes=5-99999999999999999999999999 | 5 | 299999",
                "bytes=-99999999999999999999999999 | 0 | 299999", "bytes=0007-0009 | 7 | 9",
                "'bytes=5-9,' | 5 | 9", "'bytes=, 5-9 ,,' | 5 | 9", "BYTES=5-9 | 5 | 9", "Bytes=5-9 | 5 | 9", "bYtEs=-3 | 299997 | 299999", "bytes= 5-9 | 5 | 9", "bytes=5-9  | 5 | 9"})
        void aSingleRangeIsExactlyThoseBytes(String range, int first, int last) throws Exception {
            Response response = get(contentOf(video), "Range: " + range);

            assertThat(response.status()).as(range).isEqualTo(206);
            assertThat(response.header("Content-Range")).isEqualTo("bytes " + first + "-" + last + "/" + SIZE);
            assertThat(response.header("Content-Length")).isEqualTo(String.valueOf(last - first + 1));
            assertThat(response.header("Content-Type")).isEqualTo("video/mp4");
            assertThat(response.header("Accept-Ranges")).isEqualTo("bytes");
            assertThat(response.header("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(response.body()).isEqualTo(Arrays.copyOfRange(content, first, last + 1));
        }

        @Test
        void consecutiveRangesPutTogetherAreTheFile() throws Exception {
            ByteArrayOutputStream assembled = new ByteArrayOutputStream();
            int chunk = 37_717;
            for (int start = 0; start < SIZE; start += chunk) {
                Response response = get(contentOf(video), "Range: bytes=" + start + "-" + (start + chunk - 1));
                assertThat(response.status()).isEqualTo(206);
                assembled.write(response.body());
            }

            assertThat(sha256(assembled.toByteArray())).isEqualTo(sha256(content));
            assertThat(assembled.size()).isEqualTo(SIZE);
        }
    }

    @Nested
    class Refused {

        @ParameterizedTest
        @ValueSource(strings = {
                "bytes=300000-", "bytes=300000-300005", "bytes=999999999-", "bytes=99999999999999999999999999-", "bytes=-0",
                "bytes=300000-,400000-", "bytes=-0,300000-"})
        void aRangeThatSelectsNothingIs416WithTheSizeAndASmallProblem(String range) throws Exception {
            Response response = get(contentOf(video), "Range: " + range);

            expectProblem(response, 416, "RANGE_NOT_SATISFIABLE");
            assertThat(response.header("Content-Range")).isEqualTo("bytes */" + SIZE);
            assertThat(response.header("Accept-Ranges")).isNull();
            assertThat(response.header("X-Content-Type-Options")).isNull();
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "Range: bytes=abc", "Range: bytes=", "Range: bytes=5-2", "Range: bytes=-", "Range: bytes=--5",
                "Range: bytes=1-2-3", "Range: bytes=0x10-20", "Range: bytes=+1-2", "Range: bytes=1.0-2", "Range: bytes=1 - 2",
                "Range: bytes=,", "Range: bytes= , ,", "Range: bytes=0-1;2-3", "Range: bytes=0-1,x",
                "Range: bytes=9999999999999999999-1000000000000000000",
                "Range: bytes=0-1,5-2", "Range: bytes", "Range: =0-1", "Range: bytes 0-1", "Range: by tes=0-1",
                "Range: bytes=0-1,bytes=2-3", "Range: bytes=0-1|Range: bytes=2-3", "Range: bytes=0-1|Range: items=2-3",
                "Range: bytes=0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0,0-0",
                "Range: bytes=" + MARKER})
        void aMalformedRangeIs400WhateverTheFile(String headers, CapturedOutput output) throws Exception {
            Response response = get(contentOf(video), headers.split("\\|"));

            expectProblem(response, 400, "INVALID_RANGE");
            assertThat(response.header("Content-Range")).isNull();
            assertThat(response.header("Accept-Ranges")).isNull();
            assertThat(response.header("X-Content-Type-Options")).isNull();
            assertThat(LogEvents.of(output, logStart).text()).doesNotContain(MARKER).doesNotContain("API request failed");
        }

        @Test
        void aRangeHeaderLongerThanTheLimitIs400() throws Exception {
            String within = "bytes=" + "0".repeat(RequestedRange.MAX_HEADER_LENGTH - 8) + "5-";
            String over = "bytes=" + "0".repeat(RequestedRange.MAX_HEADER_LENGTH - 7) + "5-";

            assertThat(get(contentOf(video), "Range: " + within).status()).isEqualTo(206);
            expectProblem(get(contentOf(video), "Range: " + over), 400, "INVALID_RANGE");
        }

        /**
         * RFC 9110 section 14.2: Range is evaluated only if the answer without it would be 200. A
         * request that fails for another reason gets that reason, whatever its Range header says.
         */
        @ParameterizedTest
        @ValueSource(strings = {"bytes=abc", "bytes=0-9", "bytes=999999999-", "bytes=5-2"})
        void theRangeIsNotLookedAtWhenTheRequestFailsAnyway(String range) throws Exception {
            expectProblem(get(contentOf(UUID.randomUUID()), "Range: " + range), 404, "VIDEO_NOT_FOUND");
            expectProblem(get(VIDEOS + "/not-a-uuid/content", "Range: " + range), 400, "INVALID_VIDEO_ID");
            expectProblem(get(contentOf(video) + "?x=1", "Range: " + range), 400, "UNEXPECTED_PARAMETER");
        }

        @ParameterizedTest
        @CsvSource({
                "/not-a-uuid/content, 400, INVALID_VIDEO_ID", "/1-1-1-1-1/content, 400, INVALID_VIDEO_ID",
                "/{id}/content?x=1, 400, UNEXPECTED_PARAMETER", "/{id}/content?, 400, UNEXPECTED_PARAMETER",
                "/{id}/content;x=1, 400, UNEXPECTED_PARAMETER", "/{id};x=1/content, 400, UNEXPECTED_PARAMETER",
                "/{id}/content/, 404, NOT_FOUND", "/{id}/content/x, 404, NOT_FOUND", "/{id}/Content, 404, NOT_FOUND",
                // an encoded slash: Tomcat answers before the application, with its own page and no problem code
                "/{id}/..%2F..%2Fetc%2Fpasswd, 400,", "/..%2F{id}/content, 400,", "/{id}/content%2F.., 400,",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d/content, 404, VIDEO_NOT_FOUND"})
        void aBadAddressNeverReachesAFile(String template, int status, String code) throws Exception {
            Response response = get(VIDEOS + template.replace("{id}", video.toString()));

            assertThat(response.status()).as(template).isEqualTo(status);
            if (code != null) {
                expectProblem(response, status, code);
            }
            assertThat(response.body().length).isLessThan(2_000);
            assertThat(observed.located()).as("storage was not asked for any file").isZero();
            assertThat(observed.opened()).as("no stored file was opened").isZero();
        }

        /** A client error leaves no line in the log (ARCHITECTURE 11.5); Spring would warn, quoting the method. */
        @Test
        void otherMethodsAre405WithGetAndHeadAllowedAndLogNothing(CapturedOutput output) throws Exception {
            for (String method : List.of("POST", "PUT", "DELETE", "PATCH")) {
                int logFrom = output.getAll().length();
                Response response = request(method, contentOf(video));

                expectProblem(response, 405, "METHOD_NOT_ALLOWED");
                assertThat(response.header("Allow")).contains("GET").contains("HEAD").doesNotContain("POST");
                String id = response.header("X-Request-ID");
                assertThat(LogEvents.of(output, logFrom).events()).as(method)
                        .noneMatch(event -> id.equals(event.requestId()));
            }
        }
    }

    @Nested
    class Head {

        @Test
        void headHasTheHeadersOfTheWholeFileAndNoBodyAndNeverOpensTheFile() throws Exception {
            Response response = head(contentOf(video));

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.header("Content-Type")).isEqualTo("video/mp4");
            assertThat(response.header("Content-Length")).isEqualTo(String.valueOf(SIZE));
            assertThat(response.header("Accept-Ranges")).isEqualTo("bytes");
            assertThat(response.header("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(response.body()).isEmpty();
            assertThat(observed.opened()).as("the file was never opened").isZero();
        }

        /** RFC 9110 section 14.2: range handling is defined for GET only, so HEAD ignores the header. */
        @ParameterizedTest
        @ValueSource(strings = {"bytes=0-9", "bytes=300000-", "bytes=abc", "bytes=0-9,20-29", "items=0-5", "bytes=-0"})
        void headIgnoresRangeWhateverItSays(String range) throws Exception {
            Response response = head(contentOf(video), "Range: " + range);

            assertThat(response.status()).as(range).isEqualTo(200);
            assertThat(response.header("Content-Length")).isEqualTo(String.valueOf(SIZE));
            assertThat(response.header("Content-Range")).isNull();
            assertThat(response.body()).isEmpty();
            assertThat(observed.opened()).isZero();
        }

        @Test
        void headOfALargeFileIsAnsweredWithoutReadingIt() throws Exception {
            UUID large = storeSparse(LARGE);

            Response response = head(contentOf(large));

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.header("Content-Length")).isEqualTo(String.valueOf(LARGE));
            assertThat(response.body()).isEmpty();
            assertThat(observed.opened()).isZero();
            assertThat(observed.bytesRead()).isZero();
        }

        @Test
        void headReportsTheSameErrorsAsGetWithoutABody() throws Exception {
            assertThat(head(contentOf(UUID.randomUUID())).status()).isEqualTo(404);
            assertThat(head(VIDEOS + "/not-a-uuid/content").status()).isEqualTo(400);
            assertThat(head(contentOf(UUID.randomUUID())).body()).isEmpty();
        }
    }

    /** The record exists; the file behind it does not match it. Always a 500, never a 404. */
    @Nested
    class StoredFileProblems {

        @Test
        void aRecordWithoutAFileIs500AndNotNotFound(CapturedOutput output) throws Exception {
            Files.delete(fileOf(video, "mp4"));

            for (Response response : List.of(get(contentOf(video)), get(contentOf(video), "Range: bytes=0-9"))) {
                expectProblem(response, 500, "VIDEO_CONTENT_UNAVAILABLE");
            }
            assertThat(head(contentOf(video)).status()).isEqualTo(500);
            assertLoggedWithoutPaths(output, "java.nio.file.NoSuchFileException");
        }

        @ParameterizedTest
        @ValueSource(ints = {SIZE - 1, SIZE + 1, 1})
        void aFileWhoseSizeDiffersFromTheRecordIs500(int actualSize, CapturedOutput output) throws Exception {
            Files.write(fileOf(video, "mp4"), Arrays.copyOf(content, actualSize));

            expectProblem(get(contentOf(video)), 500, "VIDEO_CONTENT_UNAVAILABLE");
            expectProblem(get(contentOf(video), "Range: bytes=0-0"), 500, "VIDEO_CONTENT_UNAVAILABLE");
            assertThat(head(contentOf(video)).status()).isEqualTo(500);
            assertThat(observed.opened()).as("nothing is read from a file that does not match its record").isZero();
            assertLoggedWithoutPaths(output, "VideoContentUnavailableException");
        }

        @Test
        void aFileThatTheServerMayNotReadIs500(CapturedOutput output) throws Exception {
            Path file = fileOf(video, "mp4");
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
            assumeFalse(Files.isReadable(file), "a superuser can read any file");
            try {
                expectProblem(get(contentOf(video)), 500, "VIDEO_CONTENT_UNAVAILABLE");
                expectProblem(get(contentOf(video), "Range: bytes=0-9"), 500, "VIDEO_CONTENT_UNAVAILABLE");
                assertThat(head(contentOf(video)).status()).as("its size can still be read").isEqualTo(200);
            } finally {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            }
            assertLoggedWithoutPaths(output, "StoredFileReadException <- java.nio.file.AccessDeniedException");
        }

        @Test
        void aDirectoryOrASymbolicLinkInPlaceOfTheFileIs500(CapturedOutput output) throws Exception {
            Path file = fileOf(video, "mp4");
            Path elsewhere = Files.createTempFile("outside-storage", ".mp4");
            files.add(elsewhere);
            Files.write(elsewhere, content);

            Files.delete(file);
            Files.createDirectory(file);
            expectProblem(get(contentOf(video)), 500, "VIDEO_CONTENT_UNAVAILABLE");
            Files.delete(file);

            Files.createSymbolicLink(file, elsewhere);
            expectProblem(get(contentOf(video)), 500, "VIDEO_CONTENT_UNAVAILABLE");
            expectProblem(get(contentOf(video), "Range: bytes=0-9"), 500, "VIDEO_CONTENT_UNAVAILABLE");
            assertThat(observed.opened()).as("a link is never followed out of the storage directory").isZero();
            assertLoggedWithoutPaths(output, "VideoStorageException");
        }
    }

    /** Failures while the content is being sent: the client's and the storage's are different things. */
    @Nested
    class TransferFailures {

        @ParameterizedTest
        @ValueSource(strings = {"", "Range: bytes=10-99999"})
        void aFileThatCannotBeOpenedIsA500ProblemWithoutMediaHeaders(String header, CapturedOutput output) throws Exception {
            observed.failOnOpen();

            Response response = get(contentOf(video), header);

            expectProblem(response, 500, "VIDEO_CONTENT_UNAVAILABLE");
            assertThat(response.header("Content-Range")).isNull();
            assertThat(response.header("Accept-Ranges")).isNull();
            assertThat(response.header("X-Content-Type-Options")).isNull();
            assertLoggedUnderTheResponsesId(response, output);
            assertLoggedWithoutPaths(output, "java.io.IOException");
        }

        /**
         * A file deleted between the check and the transfer. Spring's converter treats "file not
         * found" as nothing to send and would answer 200 with the full Content-Length and no body.
         */
        @ParameterizedTest
        @ValueSource(strings = {"", "Range: bytes=10-99999"})
        void aFileThatVanishesBeforeItIsOpenedIsA500AndNotAnEmptySuccess(String header, CapturedOutput output)
                throws Exception {
            observed.goneOnOpen();

            Response response = get(contentOf(video), header);

            expectProblem(response, 500, "VIDEO_CONTENT_UNAVAILABLE");
            assertThat(response.header("Content-Range")).isNull();
            assertLoggedUnderTheResponsesId(response, output);
            assertLoggedWithoutPaths(output, "StoredFileReadException <- java.io.FileNotFoundException");
        }

        /**
         * The file was replaced by a shorter one after the size check: the body cannot be completed,
         * and the failure is the server's, not a quietly shortened video.
         */
        @Test
        void aFileThatShrinksAfterTheCheckIsCutShortAndLoggedAsAServerError(CapturedOutput output) throws Exception {
            observed.truncateOnOpen(100_000);
            int finishedBefore = finishedRequests.count();

            Response response = get(contentOf(video), FinishedRequests.HEADER + ": 1");

            finishedRequests.awaitCount(finishedBefore + 1, WAIT);
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.body().length).isLessThanOrEqualTo(100_000);
            assertLoggedUnderTheResponsesId(response, output);
            assertLoggedWithoutPaths(output, "exceptions=dev.visualmemory.video.api.StoredFileReadException");
        }

        /**
         * HTTP/1.1 keeps a connection open for the next request. After a body that ended early the
         * server must close it: otherwise the client waits for bytes that never come, and the next
         * response on the connection would be read as the rest of the video.
         */
        @ParameterizedTest
        @ValueSource(strings = {"", "Range: bytes=0-299999"})
        void onAKeepAliveConnectionACutResponseIsFollowedByTheEndOfTheConnection(String header, CapturedOutput output)
                throws Exception {
            observed.failAfter(100_000);
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(10_000);
                OutputStream out = socket.getOutputStream();
                out.write(("GET " + contentOf(video) + " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + (header.isEmpty() ? "" : header + "\r\n") + "\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                byte[] first = socket.getInputStream().readNBytes(1_000);
                observed.reset();
                out.write(("GET " + VIDEOS + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();

                byte[] rest = socket.getInputStream().readAllBytes();

                String head = new String(first, 0, indexOfBlankLine(first), StandardCharsets.ISO_8859_1);
                assertThat(head).contains("Content-Length: 300000").doesNotContain("Connection: close");
                int received = first.length - indexOfBlankLine(first) - 4 + rest.length;
                assertThat(received).as("the body ended early and the connection with it").isBetween(1, 100_000);
                assertThat(new String(rest, StandardCharsets.ISO_8859_1)).as("no second response on this connection")
                        .doesNotContain("HTTP/1.1").doesNotContain("\"items\"").doesNotContain("\"status\"");
            } catch (SocketException reset) {
                // The server reset the connection instead of closing it in order, so the response
                // ends there for the client too, and the assertions above are skipped. A connection
                // left open, which this test exists for, still fails: the read then times out with
                // a SocketTimeoutException, which is not a SocketException.
            }
            assertThat(LogEvents.of(output, logStart).text()).doesNotContain(MARKER).doesNotContain(storage.root().toString());
            assertThat(get(contentOf(video)).body()).as("the server serves the next connection").isEqualTo(content);
        }

        /**
         * The headers and the first bytes are already on the wire, so the status cannot change:
         * the client gets a shortened body and a closed connection, never a JSON error appended
         * to video bytes, and the failure is logged as the server's.
         */
        @ParameterizedTest
        @ValueSource(strings = {"", "Range: bytes=0-299999"})
        void aReadFailureAfterTheResponseStartedCutsItShortAndIsLoggedAsAServerError(String header, CapturedOutput output)
                throws Exception {
            observed.failAfter(100_000);
            int finishedBefore = finishedRequests.count();

            Response response = get(contentOf(video), header, FinishedRequests.HEADER + ": 1");

            finishedRequests.awaitCount(finishedBefore + 1, WAIT);
            assertThat(response.status()).isIn(200, 206);
            assertThat(response.header("Content-Length")).isEqualTo(String.valueOf(SIZE));
            assertThat(response.header("Content-Type")).isEqualTo("video/mp4");
            assertThat(response.body().length).as("the body ends early").isLessThan(SIZE).isGreaterThan(0);
            assertThat(response.body()).isEqualTo(Arrays.copyOf(content, response.body().length));
            assertThat(new String(response.body(), StandardCharsets.ISO_8859_1)).doesNotContain("VIDEO_CONTENT")
                    .doesNotContain("\"status\"");
            assertThat(LogEvents.of(output, logStart).countMessages("API request failed: code=VIDEO_CONTENT_UNAVAILABLE")).isEqualTo(1);
            assertLoggedWithoutPaths(output, "java.io.IOException");
            observed.reset();
            assertThat(get(contentOf(video)).body()).isEqualTo(content);
        }

        /**
         * Spring's {@code DisconnectedClientHelper} takes a failure whose message says "Broken pipe"
         * for a client that went away. A storage error with those words must stay a storage
         * failure: the handler decides by the exception's type.
         */
        @Test
        void aStorageErrorThatReadsLikeABrokenPipeOnOpenIsStillA500Problem(CapturedOutput output) throws Exception {
            observed.storageErrorSays("Broken pipe");
            observed.failOnOpen();

            Response response = get(contentOf(video));

            expectProblem(response, 500, "VIDEO_CONTENT_UNAVAILABLE");
            assertThat(LogEvents.of(output, logStart).atLevel("ERROR")).hasSize(1);
            assertLoggedUnderTheResponsesId(response, output);
            assertLoggedWithoutPaths(output, "StoredFileReadException <- java.io.IOException");
        }

        @Test
        void aStorageErrorThatReadsLikeABrokenPipeAfterTheResponseStartedIsStillAServerError(CapturedOutput output)
                throws Exception {
            observed.storageErrorSays("Broken pipe");
            observed.failAfter(100_000);
            int finishedBefore = finishedRequests.count();

            Response response = get(contentOf(video), FinishedRequests.HEADER + ": 1");

            finishedRequests.awaitCount(finishedBefore + 1, WAIT);
            assertThat(response.body().length).as("the body ends early").isLessThan(SIZE);
            assertThat(LogEvents.of(output, logStart).atLevel("ERROR")).hasSize(1);
            assertLoggedUnderTheResponsesId(response, output);
            assertLoggedWithoutPaths(output, "StoredFileReadException <- java.io.IOException");
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "Range: bytes=1000-"})
        void aClientThatGoesAwayIsNotAServerErrorAndTheServerCarriesOn(String header, CapturedOutput output) throws Exception {
            UUID large = storeSparse(LARGE);
            int finishedBefore = finishedRequests.count();

            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.getOutputStream().write(("GET " + contentOf(large) + " HTTP/1.0\r\nHost: 127.0.0.1\r\n"
                        + FinishedRequests.HEADER + ": 1\r\n" + (header.isEmpty() ? "" : header + "\r\n") + "\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().flush();
                assertThat(socket.getInputStream().readNBytes(50_000)).hasSize(50_000);
                socket.setSoLinger(true, 0);
            }

            finishedRequests.awaitCount(finishedBefore + 1, WAIT);
            assertThat(observed.bytesRead()).as("the server stopped reading the file").isLessThan(LARGE);
            LogEvents logs = LogEvents.of(output, logStart);
            assertThat(logs.text()).doesNotContain("API request failed");
            assertThat(logs.atLevel("ERROR")).isEmpty();
            assertThat(logs.otherLines()).noneMatch(line -> line.contains("ERROR"));
            assertThat(get(contentOf(video)).body()).isEqualTo(content);
        }
    }

    @Nested
    class DatabaseUse {

        /**
         * With one pooled connection, a client that stops reading in the middle of a large file
         * would block every other request if the transfer held that connection.
         */
        @Test
        void noConnectionIsHeldWhileContentIsSent() throws Exception {
            UUID large = storeSparse(LARGE);
            HikariDataSource pool = dataSource.unwrap(HikariDataSource.class);
            int previousMaximum = pool.getMaximumPoolSize();
            int previousIdle = pool.getMinimumIdle();
            pool.getHikariConfigMXBean().setMinimumIdle(1);
            pool.getHikariConfigMXBean().setMaximumPoolSize(1);
            int finishedBefore = finishedRequests.count();
            try (Socket stalled = new Socket("127.0.0.1", port)) {
                stalled.getOutputStream().write(("GET " + contentOf(large) + " HTTP/1.0\r\nHost: 127.0.0.1\r\n"
                        + FinishedRequests.HEADER + ": 1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                stalled.getOutputStream().flush();
                assertThat(stalled.getInputStream().readNBytes(1_000)).hasSize(1_000);

                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).as("while the transfer is stalled").isZero();
                assertThat(get(VIDEOS).status()).as("another request gets the only connection").isEqualTo(200);
                assertThat(get(contentOf(video)).body()).isEqualTo(content);
                assertThat(finishedRequests.count()).as("the large transfer is still in progress").isEqualTo(finishedBefore);
                stalled.setSoLinger(true, 0);
            } finally {
                pool.getHikariConfigMXBean().setMaximumPoolSize(previousMaximum);
                pool.getHikariConfigMXBean().setMinimumIdle(previousIdle);
            }
            finishedRequests.awaitCount(finishedBefore + 1, WAIT);
        }
    }

    private void expectProblem(Response response, int status, String code) {
        assertThat(response.status()).as(response.text()).isEqualTo(status);
        assertThat(response.header("Content-Type")).isEqualTo("application/problem+json");
        assertThat(response.body().length).as("a small problem, never video bytes").isLessThan(1_000);
        JsonNode problem = json.readTree(response.text());
        assertThat(problem.get("code").asString()).isEqualTo(code);
        assertThat(problem.get("status").asInt()).isEqualTo(status);
        assertThat(problem.get("detail").asString()).isEqualTo(ProblemTexts.ofCatalogAndContent(code));
        assertThat(problem.get("instance").asString()).isEqualTo("about:blank");
        assertThat(response.text()).doesNotContain(MARKER).doesNotContain("Exception").doesNotContain("storage")
                .doesNotContain(video.toString()).doesNotContain(storage.root().toString());
    }

    /**
     * The response carries the server's identifier, also when the handler reset a response that had
     * not started, and the one failure logged for it was logged under the same identifier.
     */
    private void assertLoggedUnderTheResponsesId(Response response, CapturedOutput output) {
        String id = response.header("X-Request-ID");
        assertThat(id).matches(LogEvents.REQUEST_ID);
        assertThat(LogEvents.of(output, logStart).events()).filteredOn(event -> event.message().startsWith("API request failed"))
                .singleElement().satisfies(event -> {
                    assertThat(event.message()).startsWith("API request failed: code=VIDEO_CONTENT_UNAVAILABLE");
                    assertThat(event.requestId()).isEqualTo(id);
                });
    }

    private void assertLoggedWithoutPaths(CapturedOutput output, String exceptionClass) {
        LogEvents logs = LogEvents.of(output, logStart);
        assertThat(logs.events()).anySatisfy(event -> assertThat(event.message())
                .startsWith("API request failed: code=VIDEO_CONTENT_UNAVAILABLE, route=/api/v1/videos/{id}/content,")
                .contains(exceptionClass));
        assertThat(logs.text())
                .doesNotContain(MARKER).doesNotContain(storage.root().toString()).doesNotContain("videos/" + video)
                .doesNotContain("\tat ");
    }

    private static String contentOf(UUID id) {
        return VIDEOS + "/" + id + "/content";
    }

    private Path fileOf(UUID id, String extension) {
        Path file = storage.root().resolve("videos").resolve(id + "." + extension);
        files.add(file);
        return file;
    }

    private void insert(UUID id, String contentType, String extension, long size) {
        jdbc.update("insert into videos (id, title, storage_key, content_type, size_bytes, status, created_at)"
                        + " values (?, 'Lecture', ?, ?, ?, 'UPLOADED', ?)", id, "videos/" + id + "." + extension, contentType,
                size, OffsetDateTime.ofInstant(Instant.parse("2026-05-06T07:08:09Z"), ZoneOffset.UTC));
    }

    /** A file of zeros that takes no disk space; only its length matters to the tests that use it. */
    private UUID storeSparse(long size) throws IOException {
        UUID id = UUID.randomUUID();
        try (RandomAccessFile file = new RandomAccessFile(fileOf(id, "mp4").toFile(), "rw")) {
            file.setLength(size);
        }
        insert(id, "video/mp4", "mp4", size);
        return id;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private Response get(String target, String... headers) throws IOException {
        return request("GET", target, headers);
    }

    private Response head(String target, String... headers) throws IOException {
        return request("HEAD", target, headers);
    }

    /** One HTTP/1.0 request written byte for byte; the server closes the connection after the response. */
    private Response request(String method, String target, String... headers) throws IOException {
        StringBuilder request = new StringBuilder(method + " " + target + " HTTP/1.0\r\nHost: 127.0.0.1\r\n");
        for (String header : headers) {
            if (!header.isEmpty()) {
                request.append(header).append("\r\n");
            }
        }
        request.append("\r\n");
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            byte[] all = socket.getInputStream().readAllBytes();
            int split = indexOfBlankLine(all);
            String head = new String(all, 0, split, StandardCharsets.ISO_8859_1);
            return new Response(Integer.parseInt(head.substring(9, 12)), head, Arrays.copyOfRange(all, split + 4, all.length));
        }
    }

    private static int indexOfBlankLine(byte[] bytes) {
        for (int i = 0; i + 3 < bytes.length; i++) {
            if (bytes[i] == '\r' && bytes[i + 1] == '\n' && bytes[i + 2] == '\r' && bytes[i + 3] == '\n') {
                return i;
            }
        }
        throw new IllegalStateException("no end of headers in the response");
    }

    private record Response(int status, String head, byte[] body) {

        /** The value of a header, or null; fails if the header is sent more than once. */
        String header(String name) {
            List<String> values = head.lines().skip(1)
                    .filter(line -> line.toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT) + ":"))
                    .map(line -> line.substring(name.length() + 1).strip())
                    .toList();
            assertThat(values).as(name).hasSizeLessThanOrEqualTo(1);
            return values.isEmpty() ? null : values.get(0);
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /**
     * Wraps the application's storage bean. Files stay real {@link FileSystemResource}s, so Spring
     * treats them exactly as in production; the subclass only counts and, when armed, fails.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class ObservedStorage implements BeanPostProcessor {

        private final AtomicInteger located = new AtomicInteger();
        private final AtomicInteger opened = new AtomicInteger();
        private final java.util.concurrent.atomic.AtomicLong bytesRead = new java.util.concurrent.atomic.AtomicLong();
        private volatile boolean failOnOpen;
        private volatile boolean goneOnOpen;
        private volatile long truncateOnOpen = -1;
        private volatile long failAfter = -1;
        private volatile String storageError = "disk error";

        void reset() {
            located.set(0);
            opened.set(0);
            bytesRead.set(0);
            failOnOpen = false;
            goneOnOpen = false;
            truncateOnOpen = -1;
            failAfter = -1;
            storageError = "disk error";
        }

        void failOnOpen() {
            failOnOpen = true;
        }

        /** Shortens the file itself just before it is opened, after the service checked its size. */
        void truncateOnOpen(long size) {
            truncateOnOpen = size;
        }

        void goneOnOpen() {
            goneOnOpen = true;
        }

        void failAfter(long bytes) {
            failAfter = bytes;
        }

        /** The words of the storage's own error when it is made to fail on open or while reading. */
        void storageErrorSays(String text) {
            storageError = text;
        }

        /** How often storage was asked for a file at all, before anything is read. */
        int located() {
            return located.get();
        }

        int opened() {
            return opened.get();
        }

        long bytesRead() {
            return bytesRead.get();
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (!(bean instanceof VideoFileStorage real)) {
                return bean;
            }
            return new VideoFileStorage() {
                @Override
                public long store(StorageKey key, InputStream content, long maxBytes) {
                    return real.store(key, content, maxBytes);
                }

                @Override
                public Resource open(StorageKey key) {
                    located.incrementAndGet();
                    try {
                        return new ObservedFile(real.open(key).getFile().toPath());
                    } catch (IOException ex) {
                        throw new IllegalStateException(ex);
                    }
                }

                @Override
                public void delete(StorageKey key) {
                    real.delete(key);
                }
            };
        }

        private final class ObservedFile extends FileSystemResource {

            ObservedFile(Path path) {
                super(path);
            }

            @Override
            public InputStream getInputStream() throws IOException {
                opened.incrementAndGet();
                if (failOnOpen) {
                    throw new IOException(MARKER + " cannot open " + getPath() + ": " + storageError);
                }
                if (goneOnOpen) {
                    throw new java.io.FileNotFoundException(MARKER + " " + getPath());
                }
                if (truncateOnOpen >= 0) {
                    try (RandomAccessFile file = new RandomAccessFile(getFile(), "rw")) {
                        file.setLength(truncateOnOpen);
                    }
                }
                long limit = failAfter;
                return new FilterInputStream(super.getInputStream()) {
                    private long served;

                    @Override
                    public int read() throws IOException {
                        byte[] one = new byte[1];
                        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                    }

                    @Override
                    public int read(byte[] buffer, int offset, int length) throws IOException {
                        if (limit >= 0 && served >= limit) {
                            throw new IOException(MARKER + " " + storageError + " in " + getPath());
                        }
                        int allowed = limit >= 0 ? (int) Math.min(length, limit - served) : length;
                        int read = super.read(buffer, offset, allowed);
                        if (read > 0) {
                            served += read;
                            bytesRead.addAndGet(read);
                        }
                        return read;
                    }
                };
            }
        }
    }
}
