package dev.visualmemory;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpHandler;
import dev.visualmemory.support.AiServiceStub;
import dev.visualmemory.support.MockMvcHostConfiguration;
import dev.visualmemory.support.TestcontainersConfiguration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** The wired backend against a real HTTP stub of the ai-service, through the production client. */
@SpringBootTest
@AutoConfigureMockMvc
@Import({TestcontainersConfiguration.class, MockMvcHostConfiguration.class})
class AiServiceHealthIntegrationTest {

    private static final AtomicReference<HttpHandler> READINESS = new AtomicReference<>();
    private static final AiServiceStub STUB = AiServiceStub.start()
            .on("/health/ready", exchange -> READINESS.get().handle(exchange));

    @Autowired
    private MockMvc mvc;

    @DynamicPropertySource
    static void aiServiceProperties(DynamicPropertyRegistry registry) {
        registry.add("app.ai-service.base-url", STUB::baseUrl);
    }

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Test
    void isUpWhenTheAiServiceIsReady() throws Exception {
        READINESS.set(AiServiceStub.json(200, "{\"status\":\"UP\",\"checks\":{\"database\":\"UP\"}}"));

        mvc.perform(get("/actuator/health/ai-service"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components.aiService.status").value("UP"));
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void isDownWhenTheAiServiceReportsNotReady() throws Exception {
        READINESS.set(AiServiceStub.json(503, "{\"status\":\"DOWN\",\"checks\":{\"database\":\"DOWN\"}}"));

        assertAiServiceDownWhileBackendIsLive();
    }

    @Test
    void isDownWhenTheAiServiceAnswersInconsistently() throws Exception {
        // Read at face value this answer is ready: only the consistency check makes it DOWN.
        READINESS.set(AiServiceStub.json(200, "{\"status\":\"UP\",\"checks\":{\"database\":\"DOWN\"}}"));

        assertAiServiceDownWhileBackendIsLive();
    }

    @Test
    void isDownWhenTheAiServiceAnswersWithGarbage() throws Exception {
        READINESS.set(AiServiceStub.json(200, "<<not json>>"));

        assertAiServiceDownWhileBackendIsLive();
    }

    private void assertAiServiceDownWhileBackendIsLive() throws Exception {
        mvc.perform(get("/actuator/health/ai-service"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.components.aiService.status").value("DOWN"))
                .andExpect(jsonPath("$.components.aiService.details").doesNotExist());
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }
}
