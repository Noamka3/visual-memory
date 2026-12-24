package dev.visualmemory.video.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The video endpoints that read the database (list, details and content) when the database
 * really goes away: this class has its own PostgreSQL container and stops it. The application must
 * answer {@code 503} quickly, say nothing about the database, and stay alive.
 *
 * <p>The short connection timeout keeps each request to about a second; the context is discarded
 * afterwards, since its database is gone.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.pool-name=video-catalog-database-down-test",
        "spring.datasource.hikari.connection-timeout=1000"})
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class VideoCatalogDatabaseDownHttpTest {

    @LocalServerPort
    private int port;

    @Autowired
    private PostgreSQLContainer postgres;

    @Autowired
    private JdbcConnectionDetails connectionDetails;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void aStoppedDatabaseIs503OnEveryVideoReadWithoutDetailsAndTheApplicationStaysAlive(CapturedOutput output)
            throws Exception {
        assertThat(get("/api/v1/videos").statusCode()).as("works while the database is up").isEqualTo(200);
        String jdbcUrl = connectionDetails.getJdbcUrl();
        String databasePort = String.valueOf(postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT));
        String password = connectionDetails.getPassword();

        postgres.stop();

        HttpResponse<String> list = get("/api/v1/videos");
        HttpResponse<String> details = get("/api/v1/videos/" + UUID.randomUUID());
        HttpResponse<String> content = get("/api/v1/videos/" + UUID.randomUUID() + "/content");
        for (HttpResponse<String> response : List.of(list, details, content)) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            assertThat(response.headers().firstValue("Content-Type")).contains("application/problem+json");
            JsonNode problem = json.readTree(response.body());
            assertThat(problem.get("code").asString()).isEqualTo("DATABASE_UNAVAILABLE");
            assertThat(problem.get("detail").asString()).isEqualTo("The service is temporarily unavailable.");
            assertThat(response.body()).doesNotContain("jdbc").doesNotContain(databasePort).doesNotContain("Exception")
                    .doesNotContain("Connection").doesNotContain("postgres").doesNotContain("Hikari")
                    .doesNotContain("backend_app").doesNotContain(jdbcUrl);
            assertThat(response.body().contains(password)).as("database password in a response").isFalse();
        }
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.messages())
                .contains("API request failed: code=DATABASE_UNAVAILABLE, route=/api/v1/videos,")
                .contains("API request failed: code=DATABASE_UNAVAILABLE, route=/api/v1/videos/{id},")
                .contains("API request failed: code=DATABASE_UNAVAILABLE, route=/api/v1/videos/{id}/content,");
        assertThat(logs.messages())
                .as("the outage is identified by exception classes and SQLSTATE, not by the driver's or the pool's message")
                .containsPattern("code=DATABASE_UNAVAILABLE, route=/api/v1/videos, exceptions=\\S.*, sqlState=(08\\w{3}|57P\\d\\d)");
        assertThat(logs.text())
                .doesNotContain("Connection is not available").doesNotContain("Connection refused")
                .doesNotContain("org.hibernate.orm.jdbc.error").doesNotContain("HHH000247");
        assertThat(logs.text().contains(password)).as("database password in the log").isFalse();

        assertThat(get("/actuator/health/liveness").statusCode()).as("liveness does not depend on the database")
                .isEqualTo(200);
        assertThat(get("/api/v1/videos?size=0").statusCode()).as("validation needs no database").isEqualTo(400);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(30)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
