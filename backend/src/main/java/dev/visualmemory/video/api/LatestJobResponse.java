package dev.visualmemory.video.api;

import dev.visualmemory.ingestion.domain.IngestionJob;

/**
 * The video's latest ingestion job, as far as a client needs it: its id and status. Attempt
 * counts, schedule times and the last error stay internal; the error text may come from another
 * service.
 */
public record LatestJobResponse(String jobId, String status) {

    static LatestJobResponse from(IngestionJob job) {
        return new LatestJobResponse(job.id().value().toString(), job.status().name());
    }
}
