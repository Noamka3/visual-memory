package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.aiservice.AiServiceLivenessResponse;
import dev.visualmemory.aiservice.AiServiceReadinessResponse;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/**
 * {@link AiServiceClient} over HTTP. Each response is checked in order: HTTP status, JSON content
 * type, bounded body, decodable JSON, and consistency between body and status.
 */
final class HttpAiServiceClient implements AiServiceClient {

    static final String LIVENESS_PATH = "/health";
    static final String READINESS_PATH = "/health/ready";

    private static final List<MediaType> ACCEPTED = List.of(MediaType.APPLICATION_JSON);

    private final AiServiceHttp http;

    HttpAiServiceClient(AiServiceHttp http) {
        this.http = http;
    }

    @Override
    public AiServiceLivenessResponse checkLiveness() {
        return http.get(LIVENESS_PATH, ACCEPTED, response -> {
            response.requireStatus(HttpStatus.OK);
            return AiServiceResponseValidator.validLiveness(
                    response.status(), response.readJson(AiServiceLivenessResponse.class));
        });
    }

    @Override
    public AiServiceReadinessResponse checkReadiness() {
        return http.get(READINESS_PATH, ACCEPTED, response -> {
            response.requireStatus(HttpStatus.OK, HttpStatus.SERVICE_UNAVAILABLE);
            return AiServiceResponseValidator.validReadiness(
                    response.status(), response.readJson(AiServiceReadinessResponse.class));
        });
    }
}
