package dev.visualmemory.aiservice.infrastructure;

import static dev.visualmemory.support.RawHttpServer.head;
import static dev.visualmemory.support.RawHttpServer.writeChunk;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.aiservice.AiServiceException;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceJobClient;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.RawHttpServer;
import dev.visualmemory.support.RawHttpServer.Answer;
import dev.visualmemory.support.RawHttpServer.CloseConnection;
import dev.visualmemory.video.domain.VideoId;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.client.RestClient;

/** Answers about jobs over real connections, through the production HTTP client: sizes, times and connections. */
@ExtendWith(OutputCaptureExtension.class)
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HttpAiServiceJobClientTransportTest {

    private static final int LIMIT = 1_000_000;
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(2);
    /** Far below the read timeout, and far above what a refused answer needs. */
    private static final Duration AT_ONCE = Duration.ofSeconds(1);
    /** Far more than the buffers of both sides hold, and far less than a fast server sends in a second. */
    private static final long MANY_BYTES = 50_000_000;
    private static final JobId JOB = JobId.newId();
    private static final String JPEG_TYPE = "Content-Type: image/jpeg";
    private static final String CHUNKED = "Transfer-Encoding: chunked";

    private final RawHttpServer server = RawHttpServer.start();
    private final HttpClient httpClient;
    private final AiServiceJobClient client;

    HttpAiServiceJobClientTransportTest() {
        AiServiceProperties properties =
                new AiServiceProperties(server.baseUrl(), Duration.ofSeconds(2), READ_TIMEOUT);
        httpClient = AiServiceClientConfiguration.httpClient(properties);
        client = new HttpAiServiceJobClient(new AiServiceHttp(
                AiServiceClientConfiguration.aiServiceRestClient(RestClient.builder(), httpClient, properties)));
    }

    @AfterEach
    void stop() throws IOException {
        httpClient.shutdownNow();
        server.close();
    }

    private static byte[] jpeg(int size) {
        byte[] jpeg = new byte[size];
        jpeg[0] = (byte) 0xFF;
        jpeg[1] = (byte) 0xD8;
        jpeg[2] = (byte) 0xFF;
        jpeg[size - 2] = (byte) 0xFF;
        jpeg[size - 1] = (byte) 0xD9;
        return jpeg;
    }

    private static Answer withLength(int declaredLength, byte[] body) {
        return connection -> {
            connection.write(head(200, JPEG_TYPE, "Content-Length: " + declaredLength));
            connection.write(body);
        };
    }

    private static Answer withLength(byte[] body) {
        return withLength(body.length, body);
    }

    private static Answer withoutLength(byte[] body) {
        return connection -> {
            connection.write(head(200, JPEG_TYPE, CHUNKED));
            writeChunk(connection, body);
            writeChunk(connection, new byte[0]);
        };
    }

    private Duration timeToFailure(Class<? extends AiServiceException> expected) {
        long started = System.nanoTime();
        assertThatThrownBy(() -> client.fetchThumbnail(JOB)).isInstanceOf(expected);
        return Duration.ofNanos(System.nanoTime() - started);
    }

    // --- Size -----------------------------------------------------------------------------------

    @Test
    void acceptsAThumbnailOfExactlyTheLimitWithAndWithoutADeclaredLength() {
        server.answerWith(withLength(jpeg(LIMIT)));
        assertThat(client.fetchThumbnail(JOB)).hasValue(jpeg(LIMIT));

        server.answerWith(withoutLength(jpeg(LIMIT)));
        assertThat(client.fetchThumbnail(JOB)).hasValue(jpeg(LIMIT));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void refusesOneByteMore(String description, Answer answer) {
        server.answerWith(answer);

        assertThatThrownBy(() -> client.fetchThumbnail(JOB))
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage("Invalid AI service response: body exceeds 1,000,000 bytes.");
    }

    static Stream<Arguments> refusesOneByteMore() {
        return Stream.of(
                Arguments.of("declared", withLength(jpeg(LIMIT + 1))),
                Arguments.of("not declared", withoutLength(jpeg(LIMIT + 1))));
    }

    /** What an answer is refused for must not decide how much of it is read. */
    @ParameterizedTest(name = "{0}")
    @MethodSource
    void anEndlessBodyIsNeverReadToItsEnd(String description, byte[] head) {
        AtomicLong sentBytes = new AtomicLong();
        server.answerWith(connection -> {
            connection.write(head);
            byte[] piece = new byte[64 * 1024];
            while (true) {
                writeChunk(connection, piece);
                sentBytes.addAndGet(piece.length);
            }
        });

        assertThat(timeToFailure(AiServiceException.class)).isLessThan(AT_ONCE);
        assertThat(sentBytes.get()).isLessThan(MANY_BYTES);
        waitUntilConnectionsAre(0);
    }

    static Stream<Arguments> anEndlessBodyIsNeverReadToItsEnd() {
        return Stream.of(
                Arguments.of("a picture", head(200, JPEG_TYPE, CHUNKED)),
                Arguments.of("another type", head(200, "Content-Type: text/html", CHUNKED)),
                Arguments.of("a server error", head(503, "Content-Type: application/problem+json", CHUNKED)),
                Arguments.of("an unexpected status", head(400, "Content-Type: application/problem+json", CHUNKED)),
                Arguments.of("an error answer", head(404, "Content-Type: application/problem+json", CHUNKED)),
                Arguments.of("an error page", head(404, "Content-Type: text/html", CHUNKED)),
                Arguments.of("a declared length above the limit",
                        head(200, JPEG_TYPE, "Content-Length: 50000000000")));
    }

    /** The client does not ask for compression, so it does not unpack anything: these bytes are no picture. */
    @Test
    void neverUnpacksACompressedBody() throws IOException {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(packed)) {
            gzip.write(jpeg(1000));
        }
        server.answerWith(connection -> {
            connection.write(head(200, JPEG_TYPE, "Content-Encoding: gzip", "Content-Length: " + packed.size()));
            connection.write(packed.toByteArray());
        });

        assertThatThrownBy(() -> client.fetchThumbnail(JOB))
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessageContaining("does not begin and end like a JPEG");
    }

    /** Unpacked, these blocks are nothing at all, so a limit for the unpacked size would never be reached. */
    @Test
    void aCompressedBodyWithoutAnEndIsRefusedAtOnce() {
        byte[] gzipHeader = {0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 0, 0};
        byte[] emptyBlock = {0, 0, 0, (byte) 0xFF, (byte) 0xFF};
        byte[] manyEmptyBlocks = new byte[emptyBlock.length * 10_000];
        for (int offset = 0; offset < manyEmptyBlocks.length; offset += emptyBlock.length) {
            System.arraycopy(emptyBlock, 0, manyEmptyBlocks, offset, emptyBlock.length);
        }
        server.answerWith(connection -> {
            connection.write(head(200, JPEG_TYPE, CHUNKED, "Content-Encoding: gzip"));
            writeChunk(connection, gzipHeader);
            while (true) {
                writeChunk(connection, manyEmptyBlocks);
            }
        });

        assertThat(timeToFailure(AiServiceInvalidResponseException.class)).isLessThan(AT_ONCE);
    }

    @Test
    void aCompressedErrorThatStallsIsRefusedAtOnce() {
        server.answerWith(connection -> {
            connection.write(head(503, JPEG_TYPE, "Content-Encoding: gzip", "Content-Length: 1000"));
            connection.flush();
            Thread.sleep(READ_TIMEOUT.multipliedBy(3));
        });

        assertThat(timeToFailure(AiServiceUnavailableException.class)).isLessThan(AT_ONCE);
    }

    // --- A length that is not true ----------------------------------------------------------------

    /** The rest is not taken for a part of the picture, nor for the next answer. */
    @Test
    void aBodyLongerThanDeclaredIsCutOffAndRefusedAndTheNextAnswerIsRight() {
        server.answerWith(withLength(500, jpeg(1000)));
        assertThatThrownBy(() -> client.fetchThumbnail(JOB))
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessageContaining("does not begin and end like a JPEG");

        server.answerWith(withLength(jpeg(1000)));
        assertThat(client.fetchThumbnail(JOB)).hasValue(jpeg(1000));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void aBodyThatIsCutOffIsATemporaryProblem(String description, Answer answer) {
        server.answerWith(answer);

        assertThat(timeToFailure(AiServiceUnavailableException.class)).isLessThan(AT_ONCE);
        waitUntilConnectionsAre(0);
    }

    static Stream<Arguments> aBodyThatIsCutOffIsATemporaryProblem() {
        return Stream.of(
                Arguments.of("less than declared", closing(withLength(1000, jpeg(500)))),
                Arguments.of("chunks without an end", closing(connection -> {
                    connection.write(head(200, JPEG_TYPE, CHUNKED));
                    writeChunk(connection, jpeg(500));
                })),
                Arguments.of("only the head", closing(connection ->
                        connection.write(head(200, JPEG_TYPE, "Content-Length: 1000")))),
                Arguments.of("half of the head", closing(connection ->
                        connection.write("HTTP/1.1 200 O".getBytes(StandardCharsets.US_ASCII)))),
                Arguments.of("nothing", closing(connection -> { })));
    }

    /** Java's own exceptions quote such a header. None of them may reach a caller or the log. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Content-Length: untrusted-marker", "Content-Type: untrusted-marker"})
    void aHeaderThatCannotBeReadIsAnInvalidAnswer(String header, CapturedOutput output) {
        server.answerWith(closing(connection -> connection.write(head(200, header))));

        assertThatThrownBy(() -> client.fetchThumbnail(JOB))
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage("Invalid AI service response: unreadable headers.")
                .hasNoCause();
        assertThat(LogEvents.of(output).text()).doesNotContain("untrusted-marker");
    }

    private static Answer closing(Answer answer) {
        return connection -> {
            answer.writeTo(connection);
            connection.flush();
            throw new CloseConnection();
        };
    }

    // --- Time -------------------------------------------------------------------------------------

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void theReadTimeoutIsTheLimitForTheWholeAnswer(String description, Answer answer) {
        server.answerWith(answer);

        assertThat(timeToFailure(AiServiceUnavailableException.class))
                .isBetween(READ_TIMEOUT.minusMillis(100), READ_TIMEOUT.plus(AT_ONCE));
    }

    static Stream<Arguments> theReadTimeoutIsTheLimitForTheWholeAnswer() {
        Duration longerThanTheTimeout = READ_TIMEOUT.multipliedBy(3);
        return Stream.of(
                Arguments.of("no answer", (Answer) connection -> Thread.sleep(longerThanTheTimeout)),
                Arguments.of("a body that stops", (Answer) connection -> {
                    connection.write(head(200, JPEG_TYPE, "Content-Length: 1000"));
                    connection.write(jpeg(500));
                    connection.flush();
                    Thread.sleep(longerThanTheTimeout);
                }),
                Arguments.of("a body that trickles", trickling(200, JPEG_TYPE)),
                Arguments.of("an error answer that trickles", trickling(404, "Content-Type: application/problem+json")));
    }

    /** One byte every 50 ms: never idle for long, and never at its end. */
    private static Answer trickling(int status, String type) {
        return connection -> {
            connection.write(head(status, type, CHUNKED));
            while (true) {
                writeChunk(connection, new byte[] {' '});
                Thread.sleep(50);
            }
        };
    }

    // --- Connections ------------------------------------------------------------------------------

    @Test
    void failuresLeaveNoConnectionOpen() {
        List<Answer> badAnswers = List.of(
                withoutLength(jpeg(LIMIT + 1)),
                withLength(jpeg(LIMIT + 1)),
                closing(withLength(1000, jpeg(500))),
                connection -> connection.write(head(503, "Content-Length: 0")),
                connection -> connection.write(head(302, "Location: http://127.0.0.1:1/elsewhere", "Content-Length: 0")));
        for (int round = 0; round < 20; round++) {
            for (Answer badAnswer : badAnswers) {
                server.answerWith(badAnswer);
                timeToFailure(AiServiceException.class);
            }
        }

        // One can stay open: it is used again for the next question.
        assertThat(server.openConnections()).isLessThanOrEqualTo(1);
        server.answerWith(withLength(jpeg(10)));
        assertThat(client.fetchThumbnail(JOB)).isPresent();
    }

    @Test
    void manyThumbnailsAtTheSameTimeAreNotMixedUp() throws Exception {
        server.answerWith(withLength(jpeg(LIMIT)));
        List<Future<Optional<byte[]>>> answers = new ArrayList<>();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int caller = 0; caller < 20; caller++) {
                answers.add(callers.submit(() -> client.fetchThumbnail(JOB)));
            }
        }

        for (Future<Optional<byte[]>> answer : answers) {
            assertThat(answer.get()).hasValue(jpeg(LIMIT));
        }
    }

    /** The other question goes the same way; one test shows that it does. */
    @Test
    void theStateOfAJobIsLimitedToo() {
        server.answerWith(connection -> {
            connection.write(head(200, "Content-Type: application/json", CHUNKED));
            while (true) {
                writeChunk(connection, "          ".getBytes(StandardCharsets.US_ASCII));
            }
        });

        assertThatThrownBy(() -> client.findJob(JOB, VideoId.newId()))
                .isInstanceOf(AiServiceInvalidResponseException.class)
                .hasMessage("Invalid AI service response: body exceeds 64 KiB.");
    }

    private void waitUntilConnectionsAre(int expected) {
        long deadline = System.nanoTime() + AT_ONCE.toNanos();
        while (server.openConnections() != expected && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(server.openConnections()).isEqualTo(expected);
    }
}
