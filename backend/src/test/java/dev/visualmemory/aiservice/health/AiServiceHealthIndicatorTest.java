package dev.visualmemory.aiservice.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceReadinessResponse;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import dev.visualmemory.aiservice.ComponentStatus;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

class AiServiceHealthIndicatorTest {

    private final AiServiceClient client = mock(AiServiceClient.class);
    private final AiServiceHealthIndicator indicator = new AiServiceHealthIndicator(client);

    @Test
    void isUpWhenTheAiServiceIsReady() {
        when(client.checkReadiness()).thenReturn(
                new AiServiceReadinessResponse(ComponentStatus.UP, Map.of("database", ComponentStatus.UP)));

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).isEmpty();
    }

    @Test
    void isDownWhenTheAiServiceIsNotReady() {
        when(client.checkReadiness()).thenReturn(
                new AiServiceReadinessResponse(ComponentStatus.DOWN, Map.of("database", ComponentStatus.DOWN)));

        assertDown("not-ready");
    }

    @Test
    void isDownWhenTheAiServiceIsUnreachable() {
        when(client.checkReadiness()).thenThrow(new AiServiceUnavailableException("internal detail"));

        assertDown("unreachable");
    }

    @Test
    void isDownWhenTheAiServiceAnswersInvalidly() {
        when(client.checkReadiness()).thenThrow(new AiServiceInvalidResponseException("internal detail"));

        assertDown("invalid-response");
    }

    private void assertDown(String reason) {
        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsExactly(Map.entry(AiServiceHealthIndicator.REASON, reason));
        assertThat(health.getDetails().toString()).doesNotContain("internal detail");
    }
}
