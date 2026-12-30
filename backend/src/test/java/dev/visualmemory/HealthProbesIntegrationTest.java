package dev.visualmemory;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.hasKey;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.visualmemory.support.MockMvcHostConfiguration;
import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The backend starts and stays live while the ai-service is unreachable; only the
 * {@code ai-service} group and the root aggregate report it.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class,
        MockMvcHostConfiguration.class})
class HealthProbesIntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void livenessContainsOnlyTheApplicationState() throws Exception {
        mvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components", aMapWithSize(1)))
                .andExpect(jsonPath("$.components", hasKey("livenessState")));
    }

    @Test
    void readinessContainsOnlyTheApplicationStateAndItsOwnDatabase() throws Exception {
        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components", aMapWithSize(2)))
                .andExpect(jsonPath("$.components.readinessState.status").value("UP"))
                .andExpect(jsonPath("$.components.db.status").value("UP"));
    }

    @Test
    void aiServiceGroupReportsTheUnreachableServiceWithoutDetails() throws Exception {
        mvc.perform(get("/actuator/health/ai-service"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"))
                .andExpect(jsonPath("$.components", aMapWithSize(1)))
                .andExpect(jsonPath("$.components.aiService.status").value("DOWN"))
                .andExpect(jsonPath("$.components.aiService.details").doesNotExist());
    }

    @Test
    void rootAggregateIsDownWhileTheBackendItselfIsHealthy() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"))
                .andExpect(jsonPath("$.components.aiService.status").value("DOWN"))
                .andExpect(jsonPath("$.components.db.status").value("UP"))
                .andExpect(jsonPath("$.components.livenessState.status").value("UP"));
    }
}
