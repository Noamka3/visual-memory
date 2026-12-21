package dev.visualmemory.support;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Isolated PostgreSQL for integration tests.
 *
 * <ul>
 *   <li>Same pgvector image as development, on a dynamically mapped port.</li>
 *   <li>Random, per-run credentials; development credentials are never read.</li>
 *   <li>The real bootstrap SQL creates roles, schemas and privileges via psql.</li>
 *   <li>The application connects as backend_app, never as the container admin.</li>
 *   <li>Spring stops the container when the test context closes; Testcontainers' reaper
 *       removes it if the JVM exits abnormally.</li>
 * </ul>
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    public static final String POSTGRES_IMAGE = "pgvector/pgvector:0.8.2-pg17";
    public static final String BACKEND_ROLE = "backend_app";

    private static final String DATABASE_NAME = "visual_memory";
    private static final String BOOTSTRAP_SQL_IN_CONTAINER = "/bootstrap/01-roles-and-schemas.sql";
    private static final int PASSWORD_BYTES = 24;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String adminPassword = randomPassword();
    private final String backendPassword = randomPassword();
    private final String aiPassword = randomPassword();

    @Bean
    PostgreSQLContainer postgresContainer() {
        DockerImageName image = DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres");
        return new PostgreSQLContainer(image)
                .withDatabaseName(DATABASE_NAME)
                .withPassword(adminPassword)
                .withEnv("BACKEND_DB_PASSWORD", backendPassword)
                .withEnv("AI_DB_PASSWORD", aiPassword)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(DatabaseBootstrap.locateBootstrapSql()),
                        BOOTSTRAP_SQL_IN_CONTAINER);
    }

    @Bean
    JdbcConnectionDetails backendAppConnectionDetails(
            PostgreSQLContainer postgres, @Value("${app.db.schema}") String schema) {
        postgres.start(); // no-op if already running; the bootstrap needs a live container
        DatabaseBootstrap.apply(postgres, BOOTSTRAP_SQL_IN_CONTAINER,
                List.of(adminPassword, backendPassword, aiPassword));

        String jdbcUrl = "jdbc:postgresql://%s:%d/%s?currentSchema=%s".formatted(
                postgres.getHost(),
                postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT),
                postgres.getDatabaseName(),
                schema);
        return new BackendAppConnectionDetails(jdbcUrl, BACKEND_ROLE, backendPassword);
    }

    /** Depends on the backend connection details, so the bootstrap has created ai_app first. */
    @Bean
    AiAppJdbc aiAppJdbc(JdbcConnectionDetails backendAppConnectionDetails) {
        return new AiAppJdbc(backendAppConnectionDetails.getJdbcUrl(), aiPassword);
    }

    private static String randomPassword() {
        byte[] bytes = new byte[PASSWORD_BYTES];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
