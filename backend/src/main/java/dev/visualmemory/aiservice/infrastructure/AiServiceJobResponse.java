package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceJobStatus;
import java.util.UUID;

/** Body of {@code GET /v1/index-jobs/{jobId}} as it was sent: every member can be missing. */
record AiServiceJobResponse(
        UUID jobId,
        UUID videoId,
        AiServiceJobStatus status,
        String currentStep,
        Long durationMs,
        Boolean hasThumbnail,
        String error) {
}
