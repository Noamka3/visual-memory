package dev.visualmemory.video.api;

import static dev.visualmemory.video.application.TestVideoContent.mp4;
import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.application.FreeDiskSpace;
import dev.visualmemory.video.application.UploadCapacity;
import dev.visualmemory.video.application.UploadRefusedException;
import dev.visualmemory.video.application.VideoStorageException;
import dev.visualmemory.video.infrastructure.VideoStorageProperties;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What protects the backend from too many, too large and too slow uploads, over real connections. Only two
 * uploads are allowed at once here, and a client may pause for three seconds.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.video-upload.max-size=1MB",
        "app.slow-requests.max-pause=3s",
        "app.slow-requests.period=2s",
        "app.slow-requests.min-bytes-per-second=10KB"})
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class,
        UploadProtectionHttpTest.TwoPlacesOnASmallDisk.class})
@ExtendWith(OutputCaptureExtension.class)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UploadProtectionHttpTest {

    private static final int PLACES = 2;
    private static final int BYTES_TO_KEEP_FREE = 1_000_000;
    private static final int PLENTY = 1_000_000_000;
    private static final int LARGEST_REQUEST = 2 * 1024 * 1024;
    private static final Duration MAX_PAUSE = Duration.ofSeconds(3);
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final byte[] UPLOAD = new MultipartBody().field("title", "Lecture")
            .file("file", "a.mp4", "video/mp4", mp4(4096)).build();
    private static final String UPLOAD_HEADERS =
            "POST /api/v1/videos HTTP/1.1\r\nHost: localhost\r\nContent-Type: " + MultipartBody.CONTENT_TYPE + "\r\n";
    private static final String NEW_FOLDER =
            "POST /api/v1/folders HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n";
    private static final AtomicLong FREE_BYTES = new AtomicLong(PLENTY);
    /** How many uploads were let in so far. */
    private static final AtomicInteger ENTERED = new AtomicInteger();

    @TestConfiguration(proxyBeanMethods = false)
    static class TwoPlacesOnASmallDisk {

        @Bean
        @Primary
        UploadCapacity testCapacity() {
            FreeDiskSpace smallDisk = () -> {
                if (FREE_BYTES.get() < 0) {
                    throw new VideoStorageException("simulated: no disk");
                }
                return FREE_BYTES.get();
            };
            return new UploadCapacity(PLACES, BYTES_TO_KEEP_FREE, smallDisk) {
                @Override
                public synchronized Place enter(long requestBytes) {
                    Place place = super.enter(requestBytes);
                    ENTERED.incrementAndGet();
                    return place;
                }
            };
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private VideoStorageProperties storage;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private UploadCapacity capacity;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final List<Socket> connections = new ArrayList<>();

    @BeforeEach
    void theDiskIsLargeEnough() {
        FREE_BYTES.set(PLENTY);
    }

    /** However a test ended, all places are free again, and no temporary file is left. */
    @AfterEach
    void everythingWasGivenBack() throws Exception {
        for (Socket connection : connections) {
            connection.close();
        }
        FREE_BYTES.set(PLENTY);
        assertThatPlacesBecomeFree(PLACES);
        assertThat(filesIn(".requests")).isZero();
        assertThat(filesIn(".incoming")).isZero();
        assertThat(jdbc.queryForObject("select count(*) from unattached_files", Long.class)).isZero();
    }

    @Test
    void oneUploadTooManyIsRefusedAtOnceAndTheRestOfTheApiGoesOn() throws Exception {
        beginUploads(PLACES);

        HttpResponse<String> refused = upload(UPLOAD);

        assertProblem(refused, 503, "TOO_MANY_UPLOADS");
        assertThat(refused.headers().firstValue("Retry-After")).contains("10");
        assertThat(get("/api/v1/videos")).isEqualTo(200);
        assertThat(get("/actuator/health/liveness")).isEqualTo(200);
    }

    @Test
    void aPlaceIsFreeAgainAfterASuccessAndAfterARejection() throws Exception {
        beginUploads(PLACES - 1);

        for (int i = 0; i < 5; i++) {
            assertThat(upload(UPLOAD).statusCode()).isEqualTo(201);
            assertThat(upload(new MultipartBody().field("title", " ").build()).statusCode()).isEqualTo(400);
        }
    }

    @Test
    void aPlaceIsFreeAgainWhenTheClientDisconnects() throws Exception {
        beginUploads(PLACES);
        assertThat(upload(UPLOAD).statusCode()).isEqualTo(503);

        connections.getFirst().close();

        assertThatPlacesBecomeFree(1);
    }

    @Test
    void aClientThatStopsSendingIsAnsweredAndDisconnected(CapturedOutput output) throws Exception {
        beginUploads(PLACES);
        long started = System.nanoTime();

        String answer = readUntilClosed(connections.getFirst());

        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("waited only once").isLessThan(MAX_PAUSE.multipliedBy(2));
        assertThat(answer).startsWith("HTTP/1.1 408 ").contains("\"code\":\"REQUEST_TOO_SLOW\"")
                .contains(ProblemTexts.ofUpload("REQUEST_TOO_SLOW"));
        assertThatPlacesBecomeFree(1);
        assertThat(LogEvents.of(output).text()).as("not a failure of the server").doesNotContain("API request failed");
    }

    /** One byte from time to time: no single pause is too long. */
    @Test
    void aClientThatSendsVerySlowlyIsDisconnectedToo() throws Exception {
        beginUploads(1);
        Socket slow = connections.getFirst();
        long started = System.nanoTime();

        boolean isConnected = true;
        while (isConnected && System.nanoTime() - started < WAIT.toNanos()) {
            Thread.sleep(200);
            isConnected = sendOneByte(slow);
        }

        assertThat(isConnected).isFalse();
        assertThatPlacesBecomeFree(PLACES);
    }

    /** Spring receives a multipart body for every path, so the path must not decide. */
    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/videos", "/api/v1/%76ideos", "/api/v1/unknown", "/api/v1/folders"})
    void everyPathTakesAPlace(String path) throws Exception {
        beginUploads(PLACES);

        String answer = firstAnswerTo(path, "Content-Type: multipart/form-data; boundary=x\r\nContent-Length: 1000000");

        assertThat(answer).startsWith("HTTP/1.1 503 ").contains("TOO_MANY_UPLOADS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"multipart/form-data; boundary=x", "Multipart/Form-Data; boundary=x", "multipart/mixed; boundary=x"})
    void everyKindOfMultipartTakesAPlace(String contentType) throws Exception {
        beginUploads(PLACES);

        String answer = firstAnswerTo("/api/v1/videos", "Content-Type: " + contentType + "\r\nContent-Length: 1000000");

        assertThat(answer).startsWith("HTTP/1.1 503 ");
    }

    @Test
    void anUploadForWhichTheDiskIsTooSmallIsRefusedBeforeItIsReceived() throws Exception {
        FREE_BYTES.set(BYTES_TO_KEEP_FREE + 2L * UPLOAD.length - 1);
        assertProblem(upload(UPLOAD), 507, "NOT_ENOUGH_DISK_SPACE");

        FREE_BYTES.set(BYTES_TO_KEEP_FREE + 2L * UPLOAD.length);
        assertThat(upload(UPLOAD).statusCode()).isEqualTo(201);
    }

    @Test
    void ofTwoUploadsWithRoomForOneTheSecondIsRefused() throws Exception {
        FREE_BYTES.set(BYTES_TO_KEEP_FREE + 2L * LARGEST_REQUEST);
        begin(LARGEST_REQUEST);

        assertProblem(upload(UPLOAD), 507, "NOT_ENOUGH_DISK_SPACE");
    }

    @Test
    void ifTheDiskCannotBeAskedNothingIsReceived() throws Exception {
        long videos = jdbc.queryForObject("select count(*) from videos", Long.class);
        FREE_BYTES.set(-1);

        assertProblem(upload(UPLOAD), 500, "STORAGE_FAILED");

        assertThat(jdbc.queryForObject("select count(*) from videos", Long.class)).isEqualTo(videos);
    }

    @Test
    void aStatedSizeOverTheLimitIsRefusedBeforeAnythingIsReceived() throws Exception {
        String headers = "Content-Type: multipart/form-data; boundary=x\r\nContent-Length: ";

        assertThat(firstAnswerTo("/api/v1/videos", headers + (LARGEST_REQUEST + 1))).startsWith("HTTP/1.1 413 ");
        assertThat(firstAnswerTo("/api/v1/videos", headers + Long.MAX_VALUE)).startsWith("HTTP/1.1 413 ");
    }

    /** The space is reserved for the stated size, so there has to be one, and it has to be the real one. */
    @Test
    void anUploadWithoutAReliableSizeIsRefused() throws Exception {
        String chunked = "Content-Type: multipart/form-data; boundary=x\r\nTransfer-Encoding: chunked";

        assertThat(firstAnswerTo("/api/v1/videos", chunked)).startsWith("HTTP/1.1 411 ").contains("LENGTH_REQUIRED");
        assertThat(firstAnswerTo("/api/v1/videos", chunked + "\r\nContent-Length: 10")).startsWith("HTTP/1.1 4");
        assertThat(firstAnswerTo("/api/v1/videos", chunked.replace("Transfer-Encoding: chunked", "Content-Length: -5")))
                .startsWith("HTTP/1.1 4");
    }

    /** Tomcat hands over only as many bytes as were stated, so a larger body cannot take more space. */
    @Test
    void bytesBeyondTheStatedSizeAreNotReceived() throws Exception {
        byte[] file = mp4(500_000);
        byte[] body = new MultipartBody().field("title", "Lecture").file("file", "a.mp4", "video/mp4", file).build();
        int stated = body.length / 2;
        long videos = jdbc.queryForObject("select count(*) from videos", Long.class);
        try (Socket connection = connect()) {
            write(connection, UPLOAD_HEADERS + "Content-Length: " + stated + "\r\n\r\n");
            try {
                connection.getOutputStream().write(body);
            } catch (IOException closedByTheServer) {
                // It does not have to take the rest.
            }
            assertThat(readUntilClosed(connection)).startsWith("HTTP/1.1 400 ");
        }
        assertThat(jdbc.queryForObject("select count(*) from videos", Long.class)).isEqualTo(videos);
    }

    /** Refused requests are not read to their end, so they cannot keep the threads busy by sending slowly. */
    @Test
    void manyStalledAndRefusedRequestsDoNotBlockTheApi() throws Exception {
        beginUploads(PLACES);
        for (int i = 0; i < 300; i++) {
            begin(1_000_000);
            // The same without any of the body, for which Tomcat would wait.
            write(connect(), UPLOAD_HEADERS + "Content-Length: 1000000\r\n\r\n");
            write(connect(), "POST /api/v1/folders HTTP/1.1\r\nHost: example.org\r\nContent-Length: 1000000\r\n\r\n");
            // Not even the headers are complete.
            write(connect(), UPLOAD_HEADERS);
            // A small request that nobody limits as an upload.
            write(connect(), NEW_FOLDER + "Content-Length: 20\r\n\r\n{");
        }

        long started = System.nanoTime();
        assertThat(get("/api/v1/videos")).isEqualTo(200);
        assertThat(get("/actuator/health/liveness")).isEqualTo(200);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(MAX_PAUSE);
    }

    /** Tomcat reads all of this without handing over a single byte, so the speed could not be checked. */
    @ParameterizedTest
    @ValueSource(strings = {"1;extension=", "0\r\nTrailer: "})
    void aBodyInPiecesOfUnknownSizeIsRefusedAtOnce(String beginning) throws Exception {
        Socket connection = connect();
        write(connection, NEW_FOLDER + "Transfer-Encoding: chunked\r\n\r\n" + beginning);

        assertThat(readUntilClosed(connection)).startsWith("HTTP/1.1 411 ").contains("LENGTH_REQUIRED");
    }

    /** Whoever sends a body that nobody asked for gets the same answer as without it. */
    @Test
    void anUnwantedBodyDoesNotChangeTheAnswer() throws Exception {
        UUID folder = UUID.randomUUID();
        jdbc.update("insert into folders (id, name, created_at) values (?, ?, now())", folder, folder.toString());

        assertThat(answerTo("GET /api/v1/videos")).startsWith("HTTP/1.1 200 ").contains("\"items\"");
        assertThat(answerTo("HEAD /actuator/health/liveness")).startsWith("HTTP/1.1 200 ");
        assertThat(answerTo("DELETE /api/v1/folders/" + folder)).startsWith("HTTP/1.1 204 ");
        assertThat(answerTo("DELETE /api/v1/folders/" + folder)).startsWith("HTTP/1.1 404 ").contains("FOLDER_NOT_FOUND");
    }

    private String answerTo(String request) throws IOException {
        try (Socket connection = connect()) {
            write(connection, request + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: 2\r\n\r\n{}");
            return readUntilClosed(connection);
        }
    }

    @Test
    void aConnectionCanBeUsedAgainAfterACompleteBody() throws Exception {
        Socket connection = connect();
        for (int i = 0; i < 3; i++) {
            String name = "{\"name\":\"" + UUID.randomUUID() + "\"}";
            write(connection, NEW_FOLDER + "Content-Length: " + name.length() + "\r\n\r\n" + name);
            assertThat(readUntil(connection, "}")).startsWith("HTTP/1.1 201 ");
            // The end of an answer in pieces.
            readUntil(connection, "0\r\n\r\n");
        }
        jdbc.update("delete from folders");
    }

    private static String readUntil(Socket connection, String end) throws IOException {
        StringBuilder answer = new StringBuilder();
        while (!answer.toString().endsWith(end)) {
            int next = connection.getInputStream().read();
            assertThat(next).as("the connection stays open").isNotNegative();
            answer.append((char) next);
        }
        return answer.toString();
    }

    @Test
    void aClientThatAsksBeforeSendingIsRefusedWithoutBeingToldToGoOn() throws Exception {
        String asking = "Content-Type: multipart/form-data; boundary=x\r\nExpect: 100-continue\r\nContent-Length: ";

        assertThat(firstAnswerTo("/api/v1/videos", asking + (LARGEST_REQUEST + 1))).startsWith("HTTP/1.1 413 ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Content-Length: +5", "Content-Length: 5\r\nContent-Length: 6", "Content-Length: x"})
    void aLengthThatIsNoNumberIsABadRequestAndNoErrorOfTheServer(String length, CapturedOutput output) throws Exception {
        assertThat(firstAnswerTo("/api/v1/videos", "Content-Type: application/json\r\n" + length)).startsWith("HTTP/1.1 400 ");

        assertThat(LogEvents.of(output).events()).noneMatch(event -> event.level().equals("ERROR"));
    }

    /** These never finish by themselves; each stays connected until the end of the test. */
    private void beginUploads(int count) throws Exception {
        int expected = ENTERED.get() + count;
        for (int i = 0; i < count; i++) {
            begin(1_000_000);
        }
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (ENTERED.get() < expected) {
            assertThat(System.nanoTime()).as("waited for %d uploads to begin", count).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    private void begin(int statedBytes) throws IOException {
        write(connect(), UPLOAD_HEADERS + "Content-Length: " + statedBytes + "\r\n\r\n--" + MultipartBody.BOUNDARY
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.mp4\"\r\n\r\nbegin");
    }

    private Socket connect() throws IOException {
        Socket connection = new Socket("127.0.0.1", port);
        connection.setSoTimeout((int) WAIT.toMillis());
        connections.add(connection);
        return connection;
    }

    private static void write(Socket connection, String text) throws IOException {
        connection.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
        connection.getOutputStream().flush();
    }

    private static boolean sendOneByte(Socket connection) {
        try {
            write(connection, "x");
            return true;
        } catch (IOException disconnected) {
            return false;
        }
    }

    /** The answer to a request of which only the headers are sent. */
    private String firstAnswerTo(String path, String headers) throws IOException {
        try (Socket connection = connect()) {
            write(connection, "POST " + path + " HTTP/1.1\r\nHost: localhost\r\n" + headers + "\r\n\r\n");
            long started = System.nanoTime();
            String answer = readUntilClosed(connection);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as("not waited for the body").isLessThan(MAX_PAUSE);
            return answer;
        }
    }

    private static String readUntilClosed(Socket connection) throws IOException {
        InputStream in = connection.getInputStream();
        StringBuilder answer = new StringBuilder();
        try {
            for (int next = in.read(); next >= 0; next = in.read()) {
                answer.append((char) next);
            }
        } catch (SocketException reset) {
            // The server closes without reading the rest, which can look like this. What came before counts.
        }
        return answer.toString();
    }

    private HttpResponse<String> upload(byte[] body) throws Exception {
        return http.send(HttpRequest.newBuilder(uri("/api/v1/videos")).timeout(WAIT)
                .header("Content-Type", MultipartBody.CONTENT_TYPE)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private int get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(uri(path)).timeout(WAIT).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    /** So many uploads could enter now. */
    private void assertThatPlacesBecomeFree(int places) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!hasFreePlaces(places)) {
            assertThat(System.nanoTime()).as("waited for %d free places", places).isLessThan(deadline);
            Thread.sleep(20);
        }
    }

    private boolean hasFreePlaces(int places) {
        List<UploadCapacity.Place> taken = new ArrayList<>();
        try {
            for (int i = 0; i < places; i++) {
                taken.add(capacity.enter(1));
            }
            return true;
        } catch (UploadRefusedException refused) {
            return false;
        } finally {
            taken.forEach(UploadCapacity.Place::close);
        }
    }

    private int filesIn(String directory) throws IOException {
        Path path = storage.root().resolve(directory);
        try (Stream<Path> files = Files.list(path)) {
            return (int) files.count();
        }
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
        assertThat(response.headers().firstValue("X-Request-ID")).isPresent();
        assertThat(response.body()).contains("\"code\":\"" + code + "\"").contains(ProblemTexts.ofUpload(code)).contains("\"instance\":\"about:blank\"");
    }
}
