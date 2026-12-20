package dev.visualmemory.aiservice;

/** Body of ai-service {@code GET /health}: the process is alive (no dependencies checked). */
public record AiServiceLivenessResponse(ComponentStatus status, String service) {
}
