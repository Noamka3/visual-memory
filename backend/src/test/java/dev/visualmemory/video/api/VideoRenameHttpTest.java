package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** Renaming a video over real HTTP, down to an isolated PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class VideoRenameHttpTest {

    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07Z");
    private static final String OLD_TITLE = "Lecture";

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private VideoRepository videos;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private VideoId videoId;

    @BeforeEach
    void onlyOneVideo() {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
        videoId = VideoId.newId();
        videos.add(Video.uploaded(videoId, new VideoTitle(OLD_TITLE), VideoFormat.MP4, 10, NOW));
    }

    @Test
    void givesTheVideoTheNewTitle() throws Exception {
        HttpResponse<String> response = rename(videoId.value().toString(), "{\"title\": \"הרצאה 1 & 2\"}");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
        assertThat(storedTitle()).isEqualTo("הרצאה 1 & 2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"title\": null}", "{\"title\": \"\"}", "{\"title\": \"  \"}",
            "{\"title\": \"two\\nlines\"}"})
    void refusesAnInvalidTitleAndKeepsTheOldOne(String body) throws Exception {
        assertProblem(rename(videoId.value().toString(), body), 400, "INVALID_TITLE");

        assertThat(storedTitle()).isEqualTo(OLD_TITLE);
    }

    @Test
    void refusesATitleThatIsTooLong() throws Exception {
        String tooLong = "a".repeat(VideoTitle.MAX_LENGTH + 1);

        assertProblem(rename(videoId.value().toString(), "{\"title\": \"" + tooLong + "\"}"), 400, "INVALID_TITLE");
    }

    @Test
    void refusesAVideoThatDoesNotExist() throws Exception {
        String body = "{\"title\": \"New\"}";

        assertProblem(rename(VideoId.newId().value().toString(), body), 404, "VIDEO_NOT_FOUND");
        assertProblem(rename("abc", body), 400, "INVALID_VIDEO_ID");
        assertThat(storedTitle()).isEqualTo(OLD_TITLE);
    }

    private String storedTitle() {
        return videos.findById(videoId).orElseThrow().title().value();
    }

    private HttpResponse<String> rename(String id, String body) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + port + "/api/v1/videos/" + id + "/title");
        HttpRequest request = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains("\"code\":\"" + code + "\"");
    }
}
