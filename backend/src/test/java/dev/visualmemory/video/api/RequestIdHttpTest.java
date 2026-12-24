package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.infrastructure.VideoStorageProperties;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestEvent;
import jakarta.servlet.ServletRequestListener;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code X-Request-ID} of every response over real HTTP (embedded Tomcat, a throwaway database
 * and the real file storage), and the same identifier on what the request logs. Requests are
 * written to a raw socket, so every header is exactly as stated.
 *
 * <p>Tomcat runs with four request threads, fewer than the clients of the concurrent test, so
 * threads are reused between requests. {@link LogContextProbe} records the logging context of
 * each tracked request on Tomcat's own thread before the filters run and after they are done.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.pool-name=request-id-http-test",
        "server.tomcat.threads.max=4"})
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class,
        RequestIdHttpTest.LogContextProbe.class, RequestIdHttpTest.FailingFilter.class})
@ExtendWith(OutputCaptureExtension.class)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RequestIdHttpTest {

    private static final String VIDEOS = "/api/v1/videos";
    private static final byte[] MP4_HEADER =
            HexFormat.of().parseHex("00000020667479706973" + "6f6d0000020069736f6d69736f32617663316d703431");
    /** Larger than every buffer between the server and a client that stops reading. */
    private static final long LARGE = 64L * 1024 * 1024;
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String FAILED_CONTENT = "API request failed: code=VIDEO_CONTENT_UNAVAILABLE";

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private VideoStorageProperties storage;

    @Autowired
    private LogContextProbe probe;

    private final List<Path> files = new ArrayList<>();
    private UUID stored;
    private UUID missing;

    @BeforeEach
    void storeOneVideoAndRecordAnotherWithoutItsFile() throws IOException {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
        probe.reset();
        stored = UUID.randomUUID();
        Files.write(fileOf(stored), new byte[1_000]);
        insert(stored, 1_000);
        missing = UUID.randomUUID();
        insert(missing, 1_000);
    }

    @AfterEach
    void removeFiles() throws IOException {
        for (Path file : files) {
            Files.deleteIfExists(file);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("everyKindOfResponse")
    void everyResponseCarriesOneServerGeneratedIdThatTheBodyDoesNotRepeat(String request, int status, String header)
            throws Exception {
        Answer answer = send(request.replace("{stored}", stored.toString()).replace("{missing}", missing.toString()),
                header.isEmpty() ? new String[0] : new String[] {header});

        assertThat(answer.status()).isEqualTo(status);
        assertThat(answer.ids()).singleElement().asString().matches(LogEvents.REQUEST_ID);
        assertThat(answer.body()).doesNotContain(answer.ids().getFirst());
    }

    static Stream<Arguments> everyKindOfResponse() {
        String content = VIDEOS + "/{stored}/content";
        return Stream.of(
                Arguments.of("GET " + VIDEOS, 200, ""),
                Arguments.of("GET " + VIDEOS + "/{stored}", 200, ""),
                Arguments.of("GET " + content, 200, ""),
                Arguments.of("HEAD " + content, 200, ""),
                Arguments.of("GET " + content, 206, "Range: bytes=0-9"),
                Arguments.of("GET " + content, 416, "Range: bytes=5000-"),
                Arguments.of("GET " + VIDEOS + "/{missing}/content", 500, ""),
                Arguments.of("GET " + VIDEOS + "/" + UUID.randomUUID(), 404, ""),
                Arguments.of("GET /no-such-route", 404, ""),
                Arguments.of("GET " + VIDEOS + "/not-a-uuid", 400, ""),
                Arguments.of("GET " + VIDEOS + "?size=0", 400, ""),
                Arguments.of("DELETE " + VIDEOS, 405, ""),
                Arguments.of("GET " + VIDEOS, 406, "Accept: application/xml"),
                Arguments.of("POST " + VIDEOS, 415, "Content-Type: text/plain"),
                Arguments.of("GET /actuator/health/liveness", 200, ""));
    }

    @Test
    void anUploadAnswersWithItsId() throws Exception {
        byte[] body = new MultipartBody().field("title", "Lecture")
                .file("file", "a.mp4", "video/mp4", video(1_024)).build();

        Answer answer = send("POST " + VIDEOS, body, "Content-Type: " + MultipartBody.CONTENT_TYPE);

        assertThat(answer.status()).isEqualTo(201);
        assertThat(answer.ids()).singleElement().asString().matches(LogEvents.REQUEST_ID);
    }

    @Test
    void aServerErrorIsLoggedUnderTheIdItsResponseCarries(CapturedOutput output) throws Exception {
        Answer answer = send("GET " + VIDEOS + "/" + missing + "/content");

        assertThat(answer.status()).isEqualTo(500);
        assertThat(LogEvents.of(output).atLevel("ERROR")).singleElement().satisfies(event -> {
            assertThat(event.message()).startsWith(FAILED_CONTENT);
            assertThat(event.requestId()).isEqualTo(answer.ids().getFirst());
        });
    }

    /**
     * A failure that escapes the application reaches Tomcat's error page in a second dispatch.
     * The error page logs under the request's identifier and answers with it once.
     */
    @Test
    void theErrorPageLogsAndAnswersUnderTheRequestsId(CapturedOutput output) throws Exception {
        Answer answer = send("GET " + VIDEOS, FailingFilter.HEADER + ": 1");

        assertThat(answer.status()).isEqualTo(500);
        assertThat(answer.ids()).singleElement().asString().matches(LogEvents.REQUEST_ID);
        assertThat(LogEvents.of(output).events())
                .filteredOn(event -> event.message().startsWith("API request failed: code=INTERNAL_ERROR, route=(error dispatch)"))
                .singleElement().extracting(LogEvents.Event::requestId).isEqualTo(answer.ids().getFirst());
    }

    /** Tomcat rejects the body before the application sees it and forwards to the error page. */
    @Test
    void aRequestTheErrorPageAnswersForTomcatCarriesOneId() throws Exception {
        byte[] start = new MultipartBody().field("title", "x").buildWithoutClosingBoundary();
        String head = "POST " + VIDEOS + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                + "Content-Type: " + MultipartBody.CONTENT_TYPE + "\r\nTransfer-Encoding: chunked\r\n\r\n"
                + Integer.toHexString(start.length) + "\r\n";
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        request.writeBytes(head.getBytes(StandardCharsets.US_ASCII));
        request.writeBytes(start);
        request.writeBytes("\r\nzz-not-a-chunk-size\r\n".getBytes(StandardCharsets.US_ASCII));

        Answer answer = exchange(request.toByteArray());

        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.ids()).singleElement().asString().matches(LogEvents.REQUEST_ID);
    }

    /** A client's identifier is never trusted: it is neither answered back nor logged. */
    @ParameterizedTest
    @ValueSource(strings = {
            "X-Request-ID: client-chosen-CLIENTMARK",
            "X-Request-ID: 11111111-2222-4333-8444-555555555555",
            "X-Request-ID: first-CLIENTMARK|X-Request-ID: second-CLIENTMARK",
            "X-Request-ID: \"},\"CLIENTMARK\":\"\\t",
            "X-Request-ID: CLIENTMARK-LONG"})
    void anIncomingIdIsNeitherAnsweredNorLogged(String headers, CapturedOutput output) throws Exception {
        String[] sent = headers.replace("CLIENTMARK-LONG", "CLIENTMARK" + "x".repeat(4_000)).split("\\|");

        Answer answer = send("GET " + VIDEOS + "/" + missing + "/content", sent);

        String id = answer.ids().getFirst();
        assertThat(answer.ids()).singleElement().asString().matches(LogEvents.REQUEST_ID);
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.atLevel("ERROR")).singleElement().extracting(LogEvents.Event::requestId).isEqualTo(id);
        for (String header : sent) {
            String value = header.substring(header.indexOf(':') + 1).strip();
            assertThat(id).isNotEqualTo(value);
            assertThat(logs.text().contains(value)).as("an incoming identifier in the log").isFalse();
        }
    }

    /**
     * More clients than Tomcat has threads, every request failing with a logged error: each
     * response's identifier is on exactly one logged error, and no request thread starts or ends
     * a request with an identifier in its logging context.
     */
    @Test
    void concurrentRequestsAreEachLoggedUnderTheirOwnId(CapturedOutput output) throws Exception {
        int requests = 40;
        ExecutorService clients = Executors.newFixedThreadPool(8);
        List<Future<Answer>> pending = new ArrayList<>();
        try {
            for (int i = 0; i < requests; i++) {
                pending.add(clients.submit(
                        () -> send("GET " + VIDEOS + "/" + missing + "/content", LogContextProbe.HEADER + ": 1")));
            }
            List<String> answered = new ArrayList<>();
            for (Future<Answer> each : pending) {
                Answer answer = each.get();
                assertThat(answer.status()).isEqualTo(500);
                answered.add(answer.ids().getFirst());
            }

            assertThat(Set.copyOf(answered)).hasSize(requests);
            List<String> logged = LogEvents.of(output).events().stream()
                    .filter(event -> event.message().startsWith(FAILED_CONTENT))
                    .map(LogEvents.Event::requestId).toList();
            assertThat(logged).containsExactlyInAnyOrderElementsOf(answered);
            probe.awaitFinished(requests);
            assertThat(probe.threads()).as("requests ran on reused threads").hasSizeLessThan(requests);
            assertThat(probe.contexts()).hasSize(2 * requests).containsOnlyNulls();
        } finally {
            clients.shutdownNow();
        }
    }

    /** A client that goes away during the transfer: the thread's logging context is cleared as well. */
    @Test
    void aClientThatDisconnectsDuringTheTransferLeavesNoIdBehind() throws Exception {
        UUID large = UUID.randomUUID();
        try (RandomAccessFile file = new RandomAccessFile(fileOf(large).toFile(), "rw")) {
            file.setLength(LARGE);
        }
        insert(large, LARGE);

        String id;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.getOutputStream().write(("GET " + VIDEOS + "/" + large + "/content HTTP/1.1\r\nHost: localhost\r\n"
                    + LogContextProbe.HEADER + ": 1\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            byte[] start = socket.getInputStream().readNBytes(50_000);
            id = Answer.parse(start).ids().getFirst();
            socket.setSoLinger(true, 0);
        }

        assertThat(id).matches(LogEvents.REQUEST_ID);
        probe.awaitFinished(1);
        assertThat(probe.contexts()).hasSize(2).containsOnlyNulls();
    }

    private Answer send(String request, String... headers) throws IOException {
        return send(request, new byte[0], headers);
    }

    private Answer send(String request, byte[] body, String... headers) throws IOException {
        StringBuilder head = new StringBuilder(request).append(" HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n");
        for (String header : headers) {
            head.append(header).append("\r\n");
        }
        if (body.length > 0) {
            head.append("Content-Length: ").append(body.length).append("\r\n");
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.writeBytes(head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        bytes.writeBytes(body);
        return exchange(bytes.toByteArray());
    }

    private Answer exchange(byte[] request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout((int) Duration.ofSeconds(30).toMillis());
            socket.getOutputStream().write(request);
            socket.getOutputStream().flush();
            try (InputStream in = socket.getInputStream()) {
                return Answer.parse(in.readAllBytes());
            }
        }
    }

    private Path fileOf(UUID id) throws IOException {
        Path file = storage.root().resolve("videos").resolve(id + ".mp4");
        Files.createDirectories(file.getParent());
        files.add(file);
        return file;
    }

    private void insert(UUID id, long size) {
        jdbc.update("insert into videos (id, title, storage_key, content_type, size_bytes, status, created_at)"
                        + " values (?, 'Lecture', ?, 'video/mp4', ?, 'UPLOADED', ?)", id, "videos/" + id + ".mp4", size,
                OffsetDateTime.ofInstant(Instant.parse("2026-05-06T07:08:09Z"), ZoneOffset.UTC));
    }

    private static byte[] video(int length) {
        byte[] content = new byte[length];
        System.arraycopy(MP4_HEADER, 0, content, 0, MP4_HEADER.length);
        return content;
    }

    /** The status, the {@code X-Request-ID} values and the body of a response. */
    private record Answer(int status, List<String> ids, String body) {

        static Answer parse(byte[] response) {
            String text = new String(response, StandardCharsets.ISO_8859_1);
            int end = text.indexOf("\r\n\r\n");
            String head = end < 0 ? text : text.substring(0, end);
            List<String> lines = head.lines().toList();
            int status = Integer.parseInt(lines.getFirst().split(" ")[1]);
            List<String> ids = lines.stream().skip(1)
                    .filter(line -> line.toLowerCase(Locale.ROOT).startsWith("x-request-id:"))
                    .map(line -> line.substring(line.indexOf(':') + 1).strip()).toList();
            return new Answer(status, ids, end < 0 ? "" : text.substring(end + 4));
        }
    }

    /**
     * For requests with {@link #HEADER}, records the identifier in the logging context of Tomcat's
     * thread when the request starts, before any filter, and when it ends, after all of them.
     * Test-only.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class LogContextProbe implements ServletRequestListener {

        static final String HEADER = "X-Test-Probe-Log-Context";
        private static final String MDC_KEY = "http.request.id";

        private final List<String> contexts = Collections.synchronizedList(new ArrayList<>());
        private final Set<String> threads = ConcurrentHashMap.newKeySet();
        private final AtomicInteger finished = new AtomicInteger();

        @Override
        public void requestInitialized(ServletRequestEvent event) {
            if (tracked(event)) {
                contexts.add(MDC.get(MDC_KEY));
                threads.add(Thread.currentThread().getName());
            }
        }

        @Override
        public void requestDestroyed(ServletRequestEvent event) {
            if (tracked(event)) {
                contexts.add(MDC.get(MDC_KEY));
                finished.incrementAndGet();
            }
        }

        void reset() {
            contexts.clear();
            threads.clear();
            finished.set(0);
        }

        List<String> contexts() {
            synchronized (contexts) {
                return new ArrayList<>(contexts);
            }
        }

        Set<String> threads() {
            return Set.copyOf(threads);
        }

        void awaitFinished(int expected) throws InterruptedException {
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (finished.get() < expected && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(finished.get()).as("tracked requests Tomcat finished").isEqualTo(expected);
        }

        private static boolean tracked(ServletRequestEvent event) {
            return event.getServletRequest() instanceof HttpServletRequest request && request.getHeader(HEADER) != null;
        }
    }

    /** For requests with {@link #HEADER}, fails outside the application, as nothing in it does. Test-only. */
    @TestConfiguration(proxyBeanMethods = false)
    static class FailingFilter implements Filter {

        static final String HEADER = "X-Test-Fail-In-Filter";

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            if (request instanceof HttpServletRequest http && http.getHeader(HEADER) != null) {
                throw new IllegalStateException("simulated failure outside the application");
            }
            chain.doFilter(request, response);
        }
    }
}
