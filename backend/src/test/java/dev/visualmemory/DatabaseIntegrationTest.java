package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EntityType;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verifies the backend's database integration against an isolated container prepared by the
 * real bootstrap: connection identity, schema ownership, least privilege, Flyway and health.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class DatabaseIntegrationTest {

    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PostgreSQLContainer postgres;

    @Autowired
    private HealthEndpoint healthEndpoint;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Value("${spring.jpa.hibernate.ddl-auto}")
    private String ddlAuto;

    @Test
    void connectsAsBackendAppNotAsAdmin() {
        assertThat(query("select current_user")).isEqualTo(TestcontainersConfiguration.BACKEND_ROLE);
        assertThat(query("select current_user")).isNotEqualTo(postgres.getUsername());
    }

    @Test
    void connectsToTheIsolatedContainerOnItsDynamicPort() {
        String jdbcUrl = ((HikariDataSource) dataSource).getJdbcUrl();
        int mappedPort = postgres.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT);

        assertThat(jdbcUrl).contains(":" + mappedPort + "/");
        assertThat(query("select current_database()")).isEqualTo("visual_memory");
    }

    @Test
    void usesCoreAsTheCurrentSchema() {
        assertThat(query("select current_schema()")).isEqualTo("core");
    }

    @Test
    void schemasAreOwnedByTheirServiceRoles() {
        assertThat(schemaOwner("core")).isEqualTo("backend_app");
        assertThat(schemaOwner("retrieval")).isEqualTo("ai_app");
    }

    @Test
    void backendAppHasNoAccessToRetrievalSchema() {
        assertThat(hasSchemaPrivilege("retrieval", "USAGE")).isFalse();
        assertPermissionDenied("create table retrieval.probe(id int)");
    }

    @Test
    void backendAppCannotCreateObjectsInPublicSchema() {
        assertThat(hasSchemaPrivilege("public", "CREATE")).isFalse();
        assertPermissionDenied("create table public.probe(id int)");
    }

    @Test
    void backendAppHasNoElevatedRoleAttributes() {
        Boolean elevated = jdbc.queryForObject(
                "select rolsuper or rolcreatedb or rolcreaterole or rolreplication or rolbypassrls"
                        + " from pg_roles where rolname = current_user",
                Boolean.class);
        assertThat(elevated).isFalse();
    }

    @Test
    void flywayHistoryLivesInCoreAndIsOwnedByBackendApp() {
        String owner = jdbc.queryForObject(
                "select tableowner from pg_tables where schemaname = 'core' and tablename = 'flyway_schema_history'",
                String.class);
        assertThat(owner).isEqualTo("backend_app");
    }

    @Test
    void flywayCreatedNothingOutsideCore() {
        Integer tablesOutsideCore = jdbc.queryForObject(
                "select count(*) from pg_tables where schemaname in ('public', 'retrieval')", Integer.class);
        assertThat(tablesOutsideCore).isZero();
    }

    @Test
    void hibernateValidatesEveryEntityAgainstTheMigratedSchema() {
        // Hibernate validates every entity against its table while the context starts, and the
        // start fails on a mismatch. So this test proves validation passed by running at all; the
        // assertions guard that validation is switched on and that the entities were picked up.
        assertThat(ddlAuto).isEqualTo("validate");
        assertThat(entityManagerFactory.getMetamodel().getEntities())
                .extracting(EntityType::getName)
                .contains("VideoJpaEntity", "IngestionJobJpaEntity");
    }

    @Test
    void healthReportsDatabaseUp() {
        // The root aggregate also contains the (here unreachable) ai-service, so check the
        // backend's own readiness group instead.
        assertThat(healthEndpoint.healthForPath("readiness").getStatus()).isEqualTo(Status.UP);
        assertThat(healthEndpoint.healthForPath("db").getStatus()).isEqualTo(Status.UP);
    }

    /** Asserts that PostgreSQL rejected the statement with insufficient_privilege (SQLSTATE 42501). */
    private void assertPermissionDenied(String sql) {
        assertThatThrownBy(() -> jdbc.execute(sql))
                .isInstanceOfSatisfying(BadSqlGrammarException.class, exception ->
                        assertThat(exception.getSQLException().getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }

    private String query(String sql) {
        return jdbc.queryForObject(sql, String.class);
    }

    private String schemaOwner(String schema) {
        return jdbc.queryForObject(
                "select pg_get_userbyid(nspowner) from pg_namespace where nspname = ?", String.class, schema);
    }

    private boolean hasSchemaPrivilege(String schema, String privilege) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select has_schema_privilege(current_user, ?, ?)", Boolean.class, schema, privilege));
    }
}
