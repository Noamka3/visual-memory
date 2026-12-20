package dev.visualmemory.aiservice;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Body of ai-service {@code GET /health/ready}: overall status plus one status per dependency
 * (today only {@code database}). Returned for both {@code 200} (UP) and {@code 503} (DOWN).
 */
public record AiServiceReadinessResponse(ComponentStatus status, Map<String, ComponentStatus> checks) {

    public AiServiceReadinessResponse {
        // Unmodifiable copy that keeps null entries, so validation can reject them explicitly.
        checks = checks == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(checks));
    }

    public boolean isReady() {
        return status == ComponentStatus.UP;
    }
}
