package dev.visualmemory.folder.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The folder endpoints over real HTTP, down to an isolated PostgreSQL: the documented answers and
 * error codes, and that a folder's name never reaches a log line or an error body.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
class FolderHttpTest {

    private static final String FOLDERS = "/api/v1/folders";
    /** Used as a folder name; it may appear only in a successful answer. */
    private static final String MARKER = "MARKER-7f1b";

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
    void createsACourseAndAFolderAndListsThem() throws Exception {
        HttpResponse<String> created = send("POST", FOLDERS, "{\"name\": \" מבני נתונים \"}");
        JsonNode course = json.readTree(created.body());
        String courseId = course.get("folderId").asString();
        JsonNode folder = json.readTree(
                send("POST", FOLDERS, "{\"name\": \"Lectures\", \"parentId\": \"" + courseId + "\"}").body());

        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.headers().firstValue("Location")).contains(FOLDERS + "/" + courseId);
        assertThat(course.propertyNames()).containsExactly("folderId", "name", "parentId");
        assertThat(course.get("name").asString()).isEqualTo("מבני נתונים");
        assertThat(course.get("parentId").isNull()).isTrue();
        assertThat(folder.get("parentId").asString()).isEqualTo(courseId);

        HttpResponse<String> listed = send("GET", FOLDERS, null);
        JsonNode items = json.readTree(listed.body()).get("items");
        assertThat(listed.statusCode()).isEqualTo(200);
        assertThat(items).hasSize(2);
        assertThat(items.get(0).propertyNames()).containsExactly("folderId", "name", "parentId", "videoCount");
        assertThat(items.get(0).get("name").asString()).isEqualTo("Lectures");
        assertThat(items.get(0).get("videoCount").asLong()).isZero();
    }

    @Test
    void renamesAFolder() throws Exception {
        String id = create("Algebra");

        HttpResponse<String> renamed = send("PATCH", FOLDERS + "/" + id, "{\"name\": \"Linear Algebra\"}");

        assertThat(renamed.statusCode()).isEqualTo(200);
        assertThat(json.readTree(renamed.body()).get("name").asString()).isEqualTo("Linear Algebra");
        assertThat(send("GET", FOLDERS, null).body()).contains("Linear Algebra");
    }

    @Test
    void deletesAFolderWithContentsOnlyWhenConfirmed() throws Exception {
        String course = create("Algebra");
        send("POST", FOLDERS, "{\"name\": \"Lectures\", \"parentId\": \"" + course + "\"}");

        HttpResponse<String> refused = send("DELETE", FOLDERS + "/" + course, null);

        assertProblem(refused, 409, "FOLDER_NOT_EMPTY");
        assertThat(json.readTree(refused.body()).get("folderCount").asLong()).isOne();
        assertThat(json.readTree(refused.body()).get("videoCount").asLong()).isZero();
        assertProblem(send("DELETE", FOLDERS + "/" + course + "?withContents=yes", null), 400, "UNEXPECTED_PARAMETER");

        HttpResponse<String> deleted = send("DELETE", FOLDERS + "/" + course + "?withContents=true", null);

        assertThat(deleted.statusCode()).isEqualTo(204);
        assertThat(deleted.body()).isEmpty();
        assertThat(json.readTree(send("GET", FOLDERS, null).body()).get("items")).isEmpty();
    }

    @Test
    void answersWithTheDocumentedCodes() throws Exception {
        String course = create("Algebra");
        String inner = json.readTree(
                send("POST", FOLDERS, "{\"name\": \"Lectures\", \"parentId\": \"" + course + "\"}").body())
                .get("folderId").asString();
        String missing = UUID.randomUUID().toString();

        assertProblem(send("POST", FOLDERS, "{\"name\": \"algebra\"}"), 409, "FOLDER_NAME_TAKEN");
        assertProblem(send("POST", FOLDERS, "{\"name\": \"x\", \"parentId\": \"" + inner + "\"}"), 400, "FOLDER_TOO_DEEP");
        assertProblem(send("POST", FOLDERS, "{\"name\": \"x\", \"parentId\": \"" + missing + "\"}"), 404, "FOLDER_NOT_FOUND");
        assertProblem(send("PATCH", FOLDERS + "/" + missing, "{\"name\": \"x\"}"), 404, "FOLDER_NOT_FOUND");
        assertProblem(send("DELETE", FOLDERS + "/" + missing, null), 404, "FOLDER_NOT_FOUND");
        assertProblem(send("DELETE", FOLDERS + "/1-1-1-1-1", null), 400, "INVALID_FOLDER_ID");
        assertProblem(send("GET", FOLDERS + "?page=1", null), 400, "UNEXPECTED_PARAMETER");
        assertProblem(send("GET", FOLDERS + ";x=1", null), 400, "UNEXPECTED_PARAMETER");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{} | INVALID_FOLDER_NAME",
            "{\"name\": null} | INVALID_FOLDER_NAME",
            "{\"name\": \"  \"} | INVALID_FOLDER_NAME",
            "{\"name\": \"" + MARKER + "\\n\"} | INVALID_FOLDER_NAME",
            "{\"name\": \"x\", \"parentId\": \"" + MARKER + "\"} | INVALID_FOLDER_ID",
            "{\"name\": \"" + MARKER + " | BAD_REQUEST",
            "{\"name\": {\"" + MARKER + "\": 1}} | BAD_REQUEST",
            "null | BAD_REQUEST"})
    void refusesAnInvalidBodyWithoutRepeatingIt(String body, String code, CapturedOutput output) throws Exception {
        HttpResponse<String> response = send("POST", FOLDERS, body);

        assertProblem(response, 400, code);
        assertThat(response.body()).doesNotContain(MARKER);
        assertThat(LogEvents.of(output).text()).doesNotContain(MARKER);
    }

    @Test
    void aNameNeverReachesTheLog(CapturedOutput output) throws Exception {
        String id = create(MARKER);
        send("POST", FOLDERS, "{\"name\": \"" + MARKER + "\"}");
        send("PATCH", FOLDERS + "/" + id, "{\"name\": \"" + MARKER + " 2\"}");
        send("GET", FOLDERS, null);

        assertThat(LogEvents.of(output).text()).doesNotContain(MARKER);
    }

    private String create(String name) throws Exception {
        HttpResponse<String> created = send("POST", FOLDERS, "{\"name\": \"" + name + "\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        return json.readTree(created.body()).get("folderId").asString();
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.BodyPublisher content = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(20))
                .method(method, content)
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }
}
