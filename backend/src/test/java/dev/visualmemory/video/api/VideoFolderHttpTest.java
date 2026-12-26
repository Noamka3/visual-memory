package dev.visualmemory.video.api;

import static dev.visualmemory.video.application.TestVideoContent.mp4;
import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Videos in folders over real HTTP, down to an isolated PostgreSQL: uploading into a folder, moving
 * a video, listing the videos of one place and searching all of them by title.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class VideoFolderHttpTest {

    private static final String VIDEOS = "/api/v1/videos";
    private static final String FOLDERS = "/api/v1/folders";

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void emptyTables() {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
        jdbc.update("delete from folders");
    }

    @Test
    void uploadsIntoAFolder() throws Exception {
        String course = createCourse("Algebra");

        JsonNode uploaded = upload("In the course", course);

        String videoId = uploaded.get("videoId").asString();
        assertThat(uploaded.propertyNames()).containsExactly("videoId", "jobId", "status", "folderId");
        assertThat(uploaded.get("folderId").asString()).isEqualTo(course);
        assertThat(getJson(VIDEOS + "/" + videoId).get("folderId").asString()).isEqualTo(course);
        assertThat(getJson(FOLDERS).get("items").get(0).get("videoCount").asLong()).isOne();
    }

    @Test
    void keepsAnUploadWhoseFolderNoLongerExists() throws Exception {
        JsonNode uploaded = upload("Late", UUID.randomUUID().toString());

        assertThat(uploaded.get("folderId").isNull()).isTrue();
        assertThat(titles("?folder=none")).containsExactly("Late");
    }

    @Test
    void refusesAnUploadWithAnInvalidFolderIdOrTwoOfThem() throws Exception {
        String course = createCourse("Algebra");
        MultipartBody invalid = body("x").field("folderId", "abc");
        MultipartBody twice = body("x").field("folderId", course).field("folderId", course);

        assertProblem(post(invalid), 400, "INVALID_FOLDER_ID");
        assertProblem(post(twice), 400, "DUPLICATE_FIELD");
        assertThat(titles("")).isEmpty();
    }

    @Test
    void movesAVideoIntoAFolderAndOutOfIt() throws Exception {
        String course = createCourse("Algebra");
        String videoId = upload("Lecture", null).get("videoId").asString();

        HttpResponse<String> moved = move(videoId, "\"" + course + "\"");

        assertThat(moved.statusCode()).isEqualTo(204);
        assertThat(titles("?folder=" + course)).containsExactly("Lecture");
        assertThat(titles("?folder=none")).isEmpty();

        assertThat(move(videoId, "null").statusCode()).isEqualTo(204);
        assertThat(titles("?folder=" + course)).isEmpty();
        assertThat(titles("?folder=none")).containsExactly("Lecture");
    }

    @Test
    void refusesToMoveWhatDoesNotExist() throws Exception {
        String course = createCourse("Algebra");
        String videoId = upload("Lecture", course).get("videoId").asString();
        String missing = UUID.randomUUID().toString();

        assertProblem(move(videoId, "\"" + missing + "\""), 404, "FOLDER_NOT_FOUND");
        assertProblem(move(missing, "\"" + course + "\""), 404, "VIDEO_NOT_FOUND");
        assertProblem(move(videoId, "\"abc\""), 400, "INVALID_FOLDER_ID");
        assertProblem(move("abc", "null"), 400, "INVALID_VIDEO_ID");
        assertThat(titles("?folder=" + course)).as("the video did not move").containsExactly("Lecture");
    }

    @Test
    void pagesAndCountsOnlyTheVideosOfTheFolder() throws Exception {
        String course = createCourse("Algebra");
        upload("one", course);
        upload("two", course);
        upload("elsewhere", null);

        JsonNode page = getJson(VIDEOS + "?folder=" + course + "&page=1&size=1");

        assertThat(page.get("totalItems").asLong()).isEqualTo(2);
        assertThat(page.get("items").get(0).get("title").asString()).isEqualTo("one");
        assertThat(titles("")).containsExactly("elsewhere", "two", "one");
    }

    @ParameterizedTest
    @CsvSource({"folder=", "folder=abc", "folder=None", "folder=none&folder=none"})
    void refusesAnInvalidFolderFilter(String query) throws Exception {
        assertProblem(send("GET", VIDEOS + "?" + query, null), 400, "INVALID_FOLDER_ID");
    }

    @Test
    void searchesTitlesInTheWholeLibrary() throws Exception {
        upload("AVL Trees", createCourse("Algebra"));
        upload("Heaps", null);

        assertThat(titles("?title=avl+t")).containsExactly("AVL Trees");
        assertThat(getJson(VIDEOS + "?title=avl").get("totalItems").asLong()).isOne();
        assertProblem(send("GET", VIDEOS + "?title=", null), 400, "INVALID_TITLE_SEARCH");
    }

    private String createCourse(String name) throws Exception {
        HttpResponse<String> created = send("POST", FOLDERS, "{\"name\": \"" + name + "\"}");
        return json.readTree(created.body()).get("folderId").asString();
    }

    private static MultipartBody body(String title) {
        return new MultipartBody().field("title", title).file("file", "a.mp4", "video/mp4", mp4(1000));
    }

    private JsonNode upload(String title, String folderId) throws Exception {
        MultipartBody body = body(title);
        if (folderId != null) {
            body = body.field("folderId", folderId);
        }
        HttpResponse<String> response = post(body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return json.readTree(response.body());
    }

    private HttpResponse<String> post(MultipartBody body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri(VIDEOS))
                .header("Content-Type", MultipartBody.CONTENT_TYPE)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.build()))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** @param folderId as JSON: a quoted id, or null */
    private HttpResponse<String> move(String videoId, String folderId) throws Exception {
        return send("PUT", VIDEOS + "/" + videoId + "/folder", "{\"folderId\": " + folderId + "}");
    }

    private List<String> titles(String query) throws Exception {
        List<String> titles = new ArrayList<>();
        for (JsonNode video : getJson(VIDEOS + query).get("items")) {
            titles.add(video.get("title").asString());
        }
        return titles;
    }

    private JsonNode getJson(String path) throws Exception {
        HttpResponse<String> response = send("GET", path, null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.BodyPublisher content = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest request = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .method(method, content)
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }
}
