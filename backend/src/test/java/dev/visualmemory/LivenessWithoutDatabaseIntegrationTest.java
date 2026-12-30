package dev.visualmemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.visualmemory.support.MockMvcHostConfiguration;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Liveness depends on neither PostgreSQL nor the ai-service: with both gone, the backend is
 * still live (no restart would be triggered) while readiness reports the lost database.
 *
 * <p>Runs in its own application context and container (unique properties) and discards both
 * afterwards, because it stops the database.
 */
@SpringBootTest(properties = {
    "spring.datasource.hikari.connection-timeout=1000",
    "spring.datasource.hikari.validation-timeout=500"
})
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class,
        MockMvcHostConfiguration.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LivenessWithoutDatabaseIntegrationTest {

    private static final Duration LIVENESS_BUDGET = Duration.ofMillis(500);

    @Autowired
    private MockMvc mvc;

    @Autowired
    private PostgreSQLContainer postgres;

    @Test
    void staysLiveWhenTheDatabaseAndTheAiServiceAreGone() throws Exception {
        postgres.stop();

        long started = System.nanoTime();
        mvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(LIVENESS_BUDGET);

        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.components.db.status").value("DOWN"));
    }
}
