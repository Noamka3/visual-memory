package dev.visualmemory.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** The filter in the running application: it is registered, and its refusal looks like every other error. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class CrossSiteRequestHttpTest {

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void noFolders() {
        jdbc.update("delete from ingestion_jobs");
        jdbc.update("delete from videos");
        jdbc.update("delete from folders");
    }

    @Test
    void aChangeFromAnotherSiteIsRefusedAndChangesNothing() throws Exception {
        HttpResponse<String> response = createFolder("cross-site");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
        assertThat(response.headers().firstValue("X-Request-ID").orElseThrow()).matches(LogEvents.REQUEST_ID);
        assertThat(response.body()).isEqualTo("{\"detail\":\"Forbidden.\",\"instance\":\"about:blank\","
                + "\"status\":403,\"title\":\"Forbidden\",\"code\":\"FORBIDDEN\"}");
        assertThat(storedFolders()).isZero();
    }

    @Test
    void theSameChangeFromOurOwnSiteIsMade() throws Exception {
        HttpResponse<String> response = createFolder("same-origin");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(storedFolders()).isEqualTo(1);
    }

    private Integer storedFolders() {
        return jdbc.queryForObject("select count(*) from folders", Integer.class);
    }

    private HttpResponse<String> createFolder(String fetchSite) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/folders"))
                .header("Content-Type", "application/json")
                .header("Sec-Fetch-Site", fetchSite)
                .POST(BodyPublishers.ofString("{\"name\": \"Algebra\"}"))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
