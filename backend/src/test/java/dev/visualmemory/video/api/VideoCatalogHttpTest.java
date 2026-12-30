package dev.visualmemory.video.api;

import static dev.visualmemory.video.application.TestVideoContent.mp4;
import static dev.visualmemory.video.application.TestVideoContent.webm;
import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.infrastructure.VideoStorageProperties;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The catalog endpoints over real HTTP through embedded Tomcat and an isolated PostgreSQL
 * (Testcontainers), together with the real upload endpoint: what MockMvc cannot show (raw query
 * strings and paths as a client sends them, the whole stack down to the database, and that an
 * upload's {@code Location} really leads to its details).
 *
 * <p>The pool name gives this class its own Spring context and database; every test starts from
 * empty tables. Rows that need a chosen creation time are inserted directly.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.pool-name=video-catalog-http-test",
        // a leaked transaction then fails each later test in seconds, not after the default 30
        "spring.datasource.hikari.connection-timeout=5000",
        "app.video-upload.max-size=1MB"})
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class VideoCatalogHttpTest {

    private static final String LIST = "/api/v1/videos";
    private static final Instant BASE = Instant.parse("2026-05-06T07:08:09.123456Z");
    /** Sent in requests and stored where clients must not see it; never in a response body or a log line. */
    private static final String MARKER = "MARKER-64ad";

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private VideoStorageProperties storage;

    @Autowired
    private JdbcConnectionDetails connectionDetails;

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ObjectMapper json = new ObjectMapper();
    private final List<String> bodies = new ArrayList<>();

    @BeforeEach
    void emptyTables() {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
    }

    @Nested
    class AfterAnUpload {

        @Test
        void theLocationOfAnUploadLeadsToItsDetails() throws Exception {
            byte[] content = webm(4096);
            HttpResponse<String> uploaded = upload("My First Video", "clip.webm", "video/webm", content);
            assertThat(uploaded.statusCode()).isEqualTo(201);
            JsonNode created = json.readTree(uploaded.body());
            String videoId = created.get("videoId").asString();
            String location = uploaded.headers().firstValue("Location").orElseThrow();

            HttpResponse<String> response = get(location);

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
            JsonNode details = json.readTree(response.body());
            assertThat(details.propertyNames()).containsExactly("videoId", "title", "status", "contentType", "sizeBytes",
                    "durationMs", "createdAt", "folderId", "playbackUrl", "latestJob");
            assertThat(details.get("videoId").asString()).isEqualTo(videoId);
            assertThat(details.get("title").asString()).isEqualTo("My First Video");
            assertThat(details.get("status").asString()).isEqualTo("UPLOADED").isEqualTo(created.get("status").asString());
            assertThat(details.get("contentType").asString()).isEqualTo("video/webm");
            assertThat(details.get("sizeBytes").asLong()).isEqualTo(content.length);
            assertThat(details.get("durationMs").isNull()).isTrue();
            assertThat(Instant.parse(details.get("createdAt").asString())).isEqualTo(createdAtOf(videoId));
            assertThat(details.get("createdAt").asString()).endsWith("Z");
            assertThat(details.get("playbackUrl").asString()).isEqualTo(location + "/content");
            assertThat(details.get("latestJob").propertyNames()).containsExactly("jobId", "status");
            assertThat(details.get("latestJob").get("jobId").asString()).isEqualTo(created.get("jobId").asString());
            assertThat(details.get("latestJob").get("status").asString()).isEqualTo("PENDING");
        }

        @Test
        void thePlaybackUrlOfAnUploadReturnsTheUploadedBytes() throws Exception {
            byte[] uploaded = mp4(70_000);
            String location = upload("clip", "clip.mp4", "video/mp4", uploaded)
                    .headers().firstValue("Location").orElseThrow();
            String playbackUrl = json.readTree(get(location).body()).get("playbackUrl").asString();

            HttpResponse<byte[]> content = http.send(HttpRequest.newBuilder(uri(playbackUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());

            assertThat(content.statusCode()).isEqualTo(200);
            assertThat(content.headers().firstValue("Content-Type")).contains("video/mp4");
            assertThat(content.body()).isEqualTo(uploaded);
        }

        @Test
        void uploadedVideosAreListedNewestFirstWithTheSameFieldsAsTheirDetails() throws Exception {
            String first = idOf(upload("first", "a.mp4", "video/mp4", mp4(1000)));
            String second = idOf(upload("second", "b.webm", "video/webm", webm(2000)));

            JsonNode page = json.readTree(expectOk(get(LIST)).body());

            assertThat(page.propertyNames()).containsExactly("items", "page", "size", "totalItems", "totalPages");
            assertThat(page.get("totalItems").asLong()).isEqualTo(2);
            assertThat(page.get("totalPages").asLong()).isEqualTo(1);
            assertThat(page.get("page").asInt()).isZero();
            assertThat(page.get("size").asInt()).isEqualTo(20);
            assertThat(ids(page)).containsExactly(second, first);
            JsonNode item = page.get("items").get(0);
            assertThat(item.propertyNames()).containsExactly(
                    "videoId", "title", "status", "contentType", "sizeBytes", "durationMs", "createdAt", "folderId");
            JsonNode details = json.readTree(get(LIST + "/" + second).body());
            for (String field : item.propertyNames()) {
                assertThat(item.get(field)).as(field).isEqualTo(details.get(field));
            }
        }

        @Test
        void aTitleInAnyScriptComesBackExactly() throws Exception {
            String title = "הרצאה 3 — שלום עולם 🎬 e\u0301 中文 ".repeat(4).strip();
            title = title + "א".repeat(200 - title.codePointCount(0, title.length()));
            assertThat(title.codePointCount(0, title.length())).isEqualTo(200);
            String id = idOf(upload(title, "a.mp4", "video/mp4", mp4(1000)));

            HttpResponse<byte[]> raw = http.send(HttpRequest.newBuilder(uri(LIST + "/" + id)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());

            assertThat(json.readTree(new String(raw.body(), StandardCharsets.UTF_8)).get("title").asString()).isEqualTo(title);
            assertThat(json.readTree(get(LIST).body()).get("items").get(0).get("title").asString()).isEqualTo(title);
        }

        @Test
        void theUploadEndpointKeepsItsOwnRules() throws Exception {
            byte[] body = new MultipartBody().field("title", "x").file("file", "a.mp4", "video/mp4", mp4(500))
                    .build();
            HttpResponse<String> withQuery = send(HttpRequest.newBuilder(uri(LIST + "?page=1"))
                    .header("Content-Type", MultipartBody.CONTENT_TYPE).POST(HttpRequest.BodyPublishers.ofByteArray(body)));
            expectProblem(withQuery, 400, "UNEXPECTED_FIELD");

            HttpResponse<String> wrongMethod = send(HttpRequest.newBuilder(uri(LIST)).DELETE());
            expectProblem(wrongMethod, 405, "METHOD_NOT_ALLOWED");
            assertThat(wrongMethod.headers().firstValue("Allow").orElseThrow()).contains("GET").contains("POST");
            assertThat(videoCount()).isZero();
        }
    }

    @Nested
    class Catalog {

        @Test
        void anEmptyCatalogIsAnEmptyFirstPage() throws Exception {
            JsonNode page = json.readTree(expectOk(get(LIST)).body());

            assertThat(page.get("items").isArray()).isTrue();
            assertThat(page.get("items")).isEmpty();
            assertThat(page.get("totalItems").asLong()).isZero();
            assertThat(page.get("totalPages").asLong()).isZero();
        }

        @Test
        void theOrderIsNewestFirstAndThenByIdWhenCreationTimesAreEqual() throws Exception {
            UUID older = insertVideo("older", BASE);
            List<UUID> sameMoment = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                sameMoment.add(insertVideo("same " + i, BASE.plusSeconds(10)));
            }
            UUID newest = insertVideo("newest", BASE.plusSeconds(20));
            List<String> expected = new ArrayList<>();
            expected.add(newest.toString());
            sameMoment.stream().map(UUID::toString).sorted(VideoCatalogHttpTest::byUuidOrder).forEach(expected::add);
            expected.add(older.toString());

            assertThat(ids(json.readTree(get(LIST).body()))).containsExactlyElementsOf(expected);
            assertThat(ids(json.readTree(get(LIST).body()))).as("the same order on every request")
                    .containsExactlyElementsOf(expected);
        }

        @Test
        void pagesCoverTheCatalogOnceAndStopAtItsEnd() throws Exception {
            insertVideos(45);
            List<String> all = jdbc.queryForList("select id::text from videos order by created_at desc, id asc", String.class);

            List<String> paged = new ArrayList<>();
            for (int page = 0; page < 3; page++) {
                JsonNode body = json.readTree(expectOk(get(LIST + "?page=" + page + "&size=20")).body());
                assertThat(body.get("totalItems").asLong()).isEqualTo(45);
                assertThat(body.get("totalPages").asLong()).isEqualTo(3);
                assertThat(body.get("page").asInt()).isEqualTo(page);
                paged.addAll(ids(body));
            }

            assertThat(paged).containsExactlyElementsOf(all);
            assertThat(ids(json.readTree(get(LIST + "?page=2&size=20").body()))).as("the last page is partial").hasSize(5);
            JsonNode beyond = json.readTree(expectOk(get(LIST + "?page=3&size=20")).body());
            assertThat(beyond.get("items")).as("a page past the end is empty, not an error").isEmpty();
            assertThat(beyond.get("totalItems").asLong()).isEqualTo(45);
            assertThat(ids(json.readTree(get(LIST + "?size=100").body()))).containsExactlyElementsOf(all);
            assertThat(ids(json.readTree(get(LIST + "?size=1&page=44").body()))).containsExactly(all.get(44));
            assertThat(ids(json.readTree(get(LIST).body()))).as("default size").containsExactlyElementsOf(all.subList(0, 20));
        }

        /**
         * The catalog's size and what paging can reach are two different things: 10,150 videos are
         * reported as 102 pages of 100, but only offsets up to 10,000 can be requested.
         */
        @Test
        void aCatalogLargerThanTheOffsetLimitReportsItsRealSizeButCannotBePagedToItsEnd() throws Exception {
            insertVideos(10_150);
            String atTheLimit = jdbc.queryForObject(
                    "select id::text from videos order by created_at desc, id asc offset 10000 limit 1", String.class);

            JsonNode lastReachable = json.readTree(expectOk(get(LIST + "?page=100&size=100")).body());
            assertThat(lastReachable.get("totalItems").asLong()).isEqualTo(10_150);
            assertThat(lastReachable.get("totalPages").asLong()).isEqualTo(102);
            assertThat(ids(lastReachable)).hasSize(100).startsWith(atTheLimit);

            expectProblem(get(LIST + "?page=101&size=100"), 400, "INVALID_PAGINATION");
            assertThat(ids(json.readTree(expectOk(get(LIST + "?page=10000&size=1")).body()))).containsExactly(atTheLimit);
            expectProblem(get(LIST + "?page=10001&size=1"), 400, "INVALID_PAGINATION");
            expectProblem(get(LIST + "?page=501&size=20"), 400, "INVALID_PAGINATION");
            assertThat(ids(json.readTree(expectOk(get(LIST + "?page=500&size=20")).body()))).hasSize(20).startsWith(atTheLimit);
        }
    }

    @Nested
    class Details {

        @Test
        void theLatestJobIsTheOneAddedLastWhateverTheTimesSay() throws Exception {
            UUID video = insertVideo("with jobs", BASE);
            insertJob(video, "FAILED", BASE, MARKER);
            UUID sameTime = insertJob(video, "PENDING", BASE, null);
            assertLatestJob(video, sameTime, "PENDING");

            UUID earlierTime = insertJob(video, "FAILED", BASE.minusSeconds(30), null);
            assertLatestJob(video, earlierTime, "FAILED");
        }

        private void assertLatestJob(UUID video, UUID expectedJob, String expectedStatus) throws Exception {
            JsonNode details = json.readTree(expectOk(get(LIST + "/" + video)).body());

            assertThat(details.get("latestJob").get("jobId").asString()).isEqualTo(expectedJob.toString());
            assertThat(details.get("latestJob").get("status").asString()).isEqualTo(expectedStatus);
        }

        @Test
        void aFailedJobShowsItsStatusButNeverItsErrorOrCounters() throws Exception {
            UUID video = insertVideo("failed", BASE);
            UUID job = insertJob(video, "FAILED", BASE, MARKER + " connection to 10.0.0.7 refused");

            String body = expectOk(get(LIST + "/" + video)).body();

            JsonNode latestJob = json.readTree(body).get("latestJob");
            assertThat(latestJob.propertyNames()).containsExactly("jobId", "status");
            assertThat(latestJob.get("jobId").asString()).isEqualTo(job.toString());
            assertThat(latestJob.get("status").asString()).isEqualTo("FAILED");
            assertThat(body).doesNotContain(MARKER).doesNotContain("10.0.0.7").doesNotContain("refused");
        }

        @Test
        void aVideoWithoutAnyJobHasANullLatestJob() throws Exception {
            UUID video = insertVideo("no job", BASE);

            JsonNode details = json.readTree(expectOk(get(LIST + "/" + video)).body());

            assertThat(details.has("latestJob")).isTrue();
            assertThat(details.get("latestJob").isNull()).isTrue();
        }

        @Test
        void aKnownDurationAndAStatusOtherThanUploadedAreReported() throws Exception {
            UUID video = insertVideo("indexed", BASE);
            jdbc.update("update videos set status = 'INDEXED', duration_ms = 125000 where id = ?", video);

            JsonNode details = json.readTree(expectOk(get(LIST + "/" + video)).body());

            assertThat(details.get("status").asString()).isEqualTo("INDEXED");
            assertThat(details.get("durationMs").asLong()).isEqualTo(125_000);
            assertThat(json.readTree(get(LIST).body()).get("items").get(0).get("durationMs").asLong()).isEqualTo(125_000);
        }

        @Test
        void theIdIsMatchedInEitherCaseAndAnUnknownIdIs404() throws Exception {
            UUID video = insertVideo("case", BASE);

            assertThat(json.readTree(expectOk(get(LIST + "/" + video.toString().toUpperCase())).body())
                    .get("videoId").asString()).isEqualTo(video.toString());
            expectProblem(get(LIST + "/" + UUID.randomUUID()), 404, "VIDEO_NOT_FOUND");
        }

        /** Over a raw socket: an HTTP client library would drop a body sent in answer to HEAD. */
        @Test
        void headIsAnsweredLikeGetWithoutABodyOnBothEndpoints() throws Exception {
            UUID video = insertVideo("head", BASE);

            for (String target : List.of(LIST, LIST + "/" + video)) {
                RawResponse get = raw("GET", target);
                RawResponse head = raw("HEAD", target);

                assertThat(get.status()).as(target).isEqualTo(200);
                assertThat(get.body()).as(target).isNotEmpty();
                assertThat(head.status()).as(target).isEqualTo(200);
                assertThat(head.head()).as(target).containsIgnoringCase("Content-Type: application/json");
                assertThat(head.body()).as(target).isEmpty();
            }
            RawResponse missing = raw("HEAD", LIST + "/" + UUID.randomUUID());
            assertThat(missing.status()).isEqualTo(404);
            assertThat(missing.body()).isEmpty();
        }
    }

    /** Requests exactly as written here: the JDK client would normalize or refuse some of them. */
    @Nested
    class RawRequests {

        @ParameterizedTest
        @CsvSource({
                "?page=-1, 400, INVALID_PAGINATION", "?page=+1, 400, INVALID_PAGINATION", "?page=1.5, 400, INVALID_PAGINATION",
                "?page=, 400, INVALID_PAGINATION", "?page, 400, INVALID_PAGINATION", "?size=0, 400, INVALID_PAGINATION",
                "?size=101, 400, INVALID_PAGINATION", "?page=1&page=1, 400, INVALID_PAGINATION",
                "?size=5&size=6, 400, INVALID_PAGINATION", "?page=2147483648, 400, INVALID_PAGINATION",
                "?page=9223372036854775808, 400, INVALID_PAGINATION",
                "?page=99999999999999999999999999999999999999, 400, INVALID_PAGINATION",
                "?page=%31, 400, INVALID_PAGINATION", "?page=1%20, 400, INVALID_PAGINATION", "?page=%zz, 400, INVALID_PAGINATION",
                "?page=%00, 400, INVALID_PAGINATION", "?page=1%, 400, INVALID_PAGINATION",
                "?page=101&size=100, 400, INVALID_PAGINATION",
                "?%70age=1, 400, UNEXPECTED_PARAMETER", "?Page=1, 400, UNEXPECTED_PARAMETER", "?limit=1, 400, UNEXPECTED_PARAMETER",
                "?page=1&, 400, UNEXPECTED_PARAMETER", "?&, 400, UNEXPECTED_PARAMETER",
                "?name=" + MARKER + ", 400, UNEXPECTED_PARAMETER",
                "?title=%00" + MARKER + ", 400, INVALID_TITLE_SEARCH",
                "?page=1&x=%zz, 400, UNEXPECTED_PARAMETER", ";page=1, 400, UNEXPECTED_PARAMETER",
                ";x=" + MARKER + "?page=1, 400, UNEXPECTED_PARAMETER"})
        void aBadListRequestIsRejected(String suffix, int status, String code, CapturedOutput output) throws Exception {
            insertVideo("present", BASE);

            RawResponse response = raw("GET", LIST + suffix);

            expectProblem(response, status, code);
            assertThat(LogEvents.of(output).text()).doesNotContain(MARKER).doesNotContain("API request failed");
        }

        @ParameterizedTest
        @CsvSource({"?, 0, 20", "?page=0, 0, 20", "?size=1, 0, 1", "?size=100&page=0, 0, 100", "?page=007&size=05, 7, 5"})
        void aPlainListRequestIsAccepted(String suffix, int page, int size) throws Exception {
            RawResponse response = raw("GET", LIST + suffix);

            assertThat(response.status()).isEqualTo(200);
            JsonNode body = json.readTree(response.body());
            assertThat(body.get("page").asInt()).isEqualTo(page);
            assertThat(body.get("size").asInt()).isEqualTo(size);
        }

        @ParameterizedTest
        @CsvSource({
                "/abc, 400, INVALID_VIDEO_ID", "/1-1-1-1-1, 400, INVALID_VIDEO_ID",
                "/a4dd640f70f64ee6a8451c196c78da5d, 400, INVALID_VIDEO_ID",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5, 400, INVALID_VIDEO_ID",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d0, 400, INVALID_VIDEO_ID",
                "/%7Ba4dd640f-70f6-4ee6-a845-1c196c78da5d%7D, 400, INVALID_VIDEO_ID",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d%20, 400, INVALID_VIDEO_ID",
                "/" + MARKER + ", 400, INVALID_VIDEO_ID",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d?x=1, 400, UNEXPECTED_PARAMETER",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d?, 400, UNEXPECTED_PARAMETER",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d;x=1, 400, UNEXPECTED_PARAMETER",
                "/abc;x=" + MARKER + ", 400, UNEXPECTED_PARAMETER",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d, 404, VIDEO_NOT_FOUND",
                "/A4DD640F-70F6-4EE6-A845-1C196C78DA5D, 404, VIDEO_NOT_FOUND",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d/, 404, NOT_FOUND",
                "/a4dd640f-70f6-4ee6-a845-1c196c78da5d/details, 404, NOT_FOUND"})
        void aBadDetailsRequestIsRejected(String suffix, int status, String code, CapturedOutput output) throws Exception {
            RawResponse response = raw("GET", LIST + suffix);

            expectProblem(response, status, code);
            assertThat(LogEvents.of(output).text()).doesNotContain(MARKER).doesNotContain("API request failed");
        }

        @Test
        void aPercentEncodedIdIsTheSameIdOnceTheServerDecodedThePath() throws Exception {
            UUID video = insertVideo("encoded", BASE);
            String id = video.toString();
            String firstCharacter = "%" + HexFormat.of().toHexDigits((byte) id.charAt(0)) + id.substring(1);
            String hyphens = id.replace("-", "%2D");
            StringBuilder everyCharacter = new StringBuilder();
            for (char character : id.toCharArray()) {
                everyCharacter.append('%').append(HexFormat.of().toHexDigits((byte) character));
            }

            for (String encoded : List.of(firstCharacter, hyphens, hyphens.toLowerCase(), everyCharacter.toString())) {
                RawResponse response = raw("GET", LIST + "/" + encoded);

                assertThat(response.status()).as(encoded).isEqualTo(200);
                assertThat(json.readTree(response.body()).get("videoId").asString()).isEqualTo(id);
            }
        }

        /**
         * What decoding must not turn into a valid request. The id is one that exists, so the
         * refusal is never "just an unknown video".
         */
        @ParameterizedTest
        @CsvSource({
                // decoded once only: the result still contains a percent sign
                "%2561{rest}, 400", "{id}%2520, 400", "%25{id}, 400",
                // an encoded separator is part of the value, never a separator or a parameter
                "{id}%3Bx=1, 400", "{id}%3B, 400", "{id}%3Fx=1, 400", "{id}%26x=1, 400", "{id}%23, 400",
                "{id}%2Fcontent, 400", "{id}%2F, 400", "..%2F{id}, 400", "{id}%5C, 400",
                // malformed or dangerous encodings
                "{id}%, 400", "{id}%2, 400", "{id}%zz, 400", "%zz{rest}, 400", "{id}%00, 400", "{id}%C0%AF, 400",
                "{id}%0d%0aX-Injected:1, 400",
                // a real path parameter: refused on the id, and in another segment the route does not match
                "{id};x=1, 400", "{id};, 400", ";x=1/{id}, 404"})
        void anEncodingThatDoesNotDecodeToExactlyTheIdNeverFindsTheVideo(String template, int status) throws Exception {
            String id = insertVideo("encoded", BASE).toString();
            String target = LIST + "/" + template.replace("{id}", id).replace("{rest}", id.substring(1));

            RawResponse response = raw("GET", target);

            assertThat(response.status()).as(target).isEqualTo(status);
            assertThat(response.body()).as(target).doesNotContain(id).doesNotContain("\"videoId\"")
                    .doesNotContain("X-Injected");
            assertThat(response.head()).doesNotContain("X-Injected");
        }

        @Test
        void urlsInResponsesNeverComeFromRequestHeaders() throws Exception {
            UUID video = insertVideo("host", BASE);

            RawResponse refused = raw("GET", LIST + "/" + video, "Host: evil.example");
            assertThat(refused.status()).isEqualTo(400);
            assertThat(refused.head() + refused.body()).doesNotContain("evil").doesNotContain(video.toString());
            assertThat(refused.head()).as("the refusal can be found in the log").contains("X-Request-ID: ");
            assertThat(raw("DELETE", LIST + "/" + video, "Host: evil.example", "Sec-Fetch-Site: cross-site").status())
                    .as("the host is checked before anything else").isEqualTo(400);

            RawResponse response = raw("GET", LIST + "/" + video, "Host: 127.0.0.1:9",
                    "X-Forwarded-Host: evil.example", "X-Forwarded-Proto: https", "X-Forwarded-Prefix: /evil",
                    "Forwarded: host=evil.example;proto=https");

            assertThat(response.status()).isEqualTo(200);
            assertThat(json.readTree(response.body()).get("playbackUrl").asString())
                    .isEqualTo("/api/v1/videos/" + video + "/content");
            assertThat(response.head() + response.body()).doesNotContain("evil").doesNotContain("127.0.0.1");
        }
    }

    @Nested
    class Failures {

        @Test
        void aStoredRowThatBreaksADomainRuleIs500WithoutDetails(CapturedOutput output) throws Exception {
            UUID id = UUID.randomUUID();
            String mismatchedStorageKey = "videos/" + UUID.randomUUID() + ".mp4";
            jdbc.update("insert into videos (id, title, storage_key, content_type, size_bytes, status, created_at)"
                    + " values (?, ?, ?, 'video/mp4', 10, 'UPLOADED', ?)", id, MARKER, mismatchedStorageKey, at(BASE));

            HttpResponse<String> list = get(LIST);
            HttpResponse<String> details = get(LIST + "/" + id);

            expectProblem(list, 500, "DATABASE_FAILED");
            expectProblem(details, 500, "DATABASE_FAILED");
            assertThat(list.body() + details.body()).doesNotContain(mismatchedStorageKey).doesNotContain("storage");
            LogEvents logs = LogEvents.of(output);
            assertThat(logs.messages()).contains("code=DATABASE_FAILED, route=/api/v1/videos,")
                    .contains("code=DATABASE_FAILED, route=/api/v1/videos/{id},");
            assertThat(logs.text()).doesNotContain(MARKER).doesNotContain(mismatchedStorageKey).doesNotContain(id.toString());

            jdbc.update("delete from videos where id = ?", id);
            expectOk(get(LIST));
        }
    }

    /** Every response body of the test that just ran. */
    @AfterEach
    void noResponseContainsInternalValues() {
        String root = storage.root().toString();
        String password = connectionDetails.getPassword();
        for (String body : bodies) {
            assertThat(body.contains(password)).as("database password in a response").isFalse();
            assertThat(body).doesNotContain(root).doesNotContain("storageKey").doesNotContain("storage_key")
                    .doesNotContain(".incoming").doesNotContain("jdbc:").doesNotContain("backend_app")
                    .doesNotContain("lastError").doesNotContain("Exception").doesNotContain("org.").doesNotContain(MARKER);
        }
        bodies.clear();
    }

    private HttpResponse<String> expectOk(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response;
    }

    private void expectProblem(HttpResponse<String> response, int status, String code) {
        expectProblem(new RawResponse(response.statusCode(),
                "Content-Type: " + response.headers().firstValue("Content-Type").orElse(""), response.body()), status, code);
    }

    private void expectProblem(RawResponse response, int status, String code) {
        assertThat(response.status()).as(response.body()).isEqualTo(status);
        assertThat(response.head()).containsIgnoringCase("Content-Type: application/problem+json");
        JsonNode problem = json.readTree(response.body());
        assertThat(problem.get("status").asInt()).isEqualTo(status);
        assertThat(problem.get("code").asString()).isEqualTo(code);
        assertThat(problem.get("detail").asString()).isEqualTo(ProblemTexts.ofCatalogAndContent(code));
        assertThat(problem.propertyNames()).containsExactlyInAnyOrder("title", "status", "detail", "instance", "code");
        assertThat(problem.get("instance").asString()).isIn("about:blank", LIST);
        assertThat(response.body()).doesNotContain("a4dd640f").doesNotContain("A4DD640F");
    }

    private HttpResponse<String> get(String pathAndQuery) throws Exception {
        return send(HttpRequest.newBuilder(uri(pathAndQuery)).GET());
    }

    private HttpResponse<String> upload(String title, String filename, String contentType, byte[] content) throws Exception {
        byte[] body = new MultipartBody().field("title", title).file("file", filename, contentType, content).build();
        return send(HttpRequest.newBuilder(uri(LIST)).header("Content-Type", MultipartBody.CONTENT_TYPE)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
    }

    private String idOf(HttpResponse<String> uploaded) {
        assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(201);
        return json.readTree(uploaded.body()).get("videoId").asString();
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        HttpResponse<String> response = http.send(request.timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        bodies.add(response.body());
        return response;
    }

    /** One HTTP/1.0 request written byte for byte; the server closes the connection after the response. */
    private RawResponse raw(String method, String target, String... headers) throws Exception {
        StringBuilder request = new StringBuilder(method + " " + target + " HTTP/1.0\r\n");
        if (headers.length == 0) {
            request.append("Host: 127.0.0.1\r\n");
        }
        for (String header : headers) {
            request.append(header).append("\r\n");
        }
        request.append("\r\n");
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            String response = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int split = response.indexOf("\r\n\r\n");
            String head = response.substring(0, split);
            String body = response.substring(split + 4);
            bodies.add(body);
            return new RawResponse(Integer.parseInt(head.substring(9, 12)), head, body);
        }
    }

    private record RawResponse(int status, String head, String body) {
    }

    private URI uri(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + port + pathAndQuery);
    }

    private UUID insertVideo(String title, Instant createdAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into videos (id, title, storage_key, content_type, size_bytes, status, created_at)"
                + " values (?, ?, ?, 'video/mp4', 10, 'UPLOADED', ?)", id, title, "videos/" + id + ".mp4", at(createdAt));
        return id;
    }

    /** {@code count} videos in one statement; groups of three share a creation time, so ties are ordered by id. */
    private void insertVideos(int count) {
        jdbc.update("insert into videos (id, title, storage_key, content_type, size_bytes, status, created_at)"
                + " select id, 'video ' || n, 'videos/' || id || '.mp4', 'video/mp4', 10, 'UPLOADED',"
                + " ?::timestamptz + (n / 3) * interval '1 second'"
                + " from (select gen_random_uuid() as id, n from generate_series(1, ?) as n) as generated", at(BASE), count);
    }

    private UUID insertJob(UUID videoId, String status, Instant createdAt, String lastError) {
        UUID id = UUID.randomUUID();
        OffsetDateTime at = at(createdAt);
        jdbc.update("insert into ingestion_jobs (id, video_id, status, submit_attempts, next_attempt_at, last_error,"
                + " created_at, updated_at) values (?, ?, ?, 3, ?, ?, ?, ?)", id, videoId, status, at, lastError, at, at);
        return id;
    }

    private Instant createdAtOf(String videoId) {
        return jdbc.queryForObject("select created_at from videos where id = ?", OffsetDateTime.class,
                UUID.fromString(videoId)).toInstant();
    }

    private long videoCount() {
        return jdbc.queryForObject("select count(*) from videos", Long.class);
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** PostgreSQL orders uuid values by their bytes, which is the order of their lower-case text. */
    private static int byUuidOrder(String left, String right) {
        return left.compareTo(right);
    }

    private static List<String> ids(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("videoId").asString()));
        return ids;
    }
}
