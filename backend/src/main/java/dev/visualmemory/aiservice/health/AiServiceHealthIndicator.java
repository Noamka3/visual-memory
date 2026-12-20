package dev.visualmemory.aiservice.health;

import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Reports ai-service readiness as the {@code aiService} health component.
 *
 * <p>It belongs only to the {@code ai-service} health group (and the root aggregate), never to
 * the backend's liveness or readiness groups. Details are fixed reason codes, never exception
 * messages or response content.
 */
@Component
public class AiServiceHealthIndicator implements HealthIndicator {

    static final String REASON = "reason";

    private final AiServiceClient aiServiceClient;

    public AiServiceHealthIndicator(AiServiceClient aiServiceClient) {
        this.aiServiceClient = aiServiceClient;
    }

    @Override
    public Health health() {
        try {
            return aiServiceClient.checkReadiness().isReady()
                    ? Health.up().build()
                    : Health.down().withDetail(REASON, "not-ready").build();
        } catch (AiServiceUnavailableException ex) {
            return Health.down().withDetail(REASON, "unreachable").build();
        } catch (AiServiceInvalidResponseException ex) {
            return Health.down().withDetail(REASON, "invalid-response").build();
        }
    }
}
