package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;

import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * {@code V4__number_ingestion_jobs.sql} on a database that already has jobs. The real migrations run up to
 * version 3 in a schema of their own, jobs are added, and then version 4 follows.
 */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class IngestionJobOrderMigrationTest {

    private static final String SCHEMA = "job_order_test";
    private static final OffsetDateTime NOON = OffsetDateTime.of(2026, 1, 1, 12, 0, 0, 0, ZoneOffset.UTC);
    private static final UUID SMALLER_ID = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID LARGER_ID = UUID.fromString("ffffffff-0000-4000-8000-000000000001");

    @Autowired
    private DataSource backendDataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PostgreSQLContainer postgres;

    private JdbcTemplate admin;

    @BeforeEach
    void anEmptySchemaBeforeTheMigration() {
        admin = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        dropSchema();
        admin.execute("create schema " + SCHEMA + " authorization " + TestcontainersConfiguration.BACKEND_ROLE);
        migrateTo("3");
    }

    @AfterEach
    void dropSchema() {
        admin.execute("drop schema if exists " + SCHEMA + " cascade");
    }

    @Test
    void existingJobsAreNumberedByTimeAndNotByTheOrderInTheTable() {
        UUID video = addVideo();
        UUID newest = addJob(UUID.randomUUID(), video, NOON.plusHours(2));
        UUID oldest = addJob(UUID.randomUUID(), video, NOON);
        UUID middle = addJob(UUID.randomUUID(), video, NOON.plusHours(1));

        migrateTo("4");

        assertThat(jobsInOrder()).containsExactly(oldest, middle, newest);
        assertThat(numbers()).containsExactly(1L, 2L, 3L);
    }

    /** Until now the smaller id counted as the newer one. The latest job of a video must not change. */
    @Test
    void ofTwoJobsWithTheSameTimeTheOneThatWasTheLatestStaysTheLatest() {
        UUID video = addVideo();
        addJob(SMALLER_ID, video, NOON);
        addJob(LARGER_ID, video, NOON);

        migrateTo("4");

        assertThat(jobsInOrder()).containsExactly(LARGER_ID, SMALLER_ID);
    }

    @Test
    void theNextJobIsNewerThanAllExistingOnes() {
        UUID video = addVideo();
        addJob(UUID.randomUUID(), video, NOON);
        addJob(UUID.randomUUID(), addVideo(), NOON.plusHours(1));

        migrateTo("4");
        UUID added = addJob(UUID.randomUUID(), video, NOON.minusYears(1));

        assertThat(jobsInOrder()).last().isEqualTo(added);
        assertThat(numbers()).containsExactly(1L, 2L, 3L);
    }

    @Test
    void theFirstJobOfAnEmptyDatabaseIsNumberOne() {
        migrateTo("4");

        addJob(UUID.randomUUID(), addVideo(), NOON);

        assertThat(numbers()).containsExactly(1L);
    }

    private void migrateTo(String version) {
        Flyway.configure()
                .dataSource(backendDataSource)
                .schemas(SCHEMA)
                .defaultSchema(SCHEMA)
                .createSchemas(false)
                .target(version)
                .load()
                .migrate();
    }

    private UUID addVideo() {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into job_order_test.videos (id, title, storage_key, content_type, size_bytes, status, created_at)
                values (?, 'Lecture', ?, 'video/mp4', 1, 'UPLOADED', ?)
                """, id, "videos/" + id + ".mp4", NOON);
        return id;
    }

    private UUID addJob(UUID id, UUID videoId, OffsetDateTime createdAt) {
        jdbc.update("""
                insert into job_order_test.ingestion_jobs (id, video_id, status, created_at, updated_at)
                values (?, ?, 'FAILED', ?, ?)
                """, id, videoId, createdAt, createdAt);
        return id;
    }

    private List<UUID> jobsInOrder() {
        return jdbc.queryForList("select id from job_order_test.ingestion_jobs order by accepted_order", UUID.class);
    }

    private List<Long> numbers() {
        return jdbc.queryForList(
                "select accepted_order from job_order_test.ingestion_jobs order by accepted_order", Long.class);
    }
}
