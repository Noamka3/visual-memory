package dev.visualmemory.ingestion.domain;

import java.util.Set;

/**
 * Lifecycle of an ingestion job (core.ingestion_jobs.status), exactly as in the state diagram
 * of ARCHITECTURE §5.2. PENDING to PENDING is a claim or a scheduled retry; SUBMITTED or
 * PROCESSING back to PENDING is a resubmission after the ai-service lost the job.
 * SUCCEEDED and FAILED are final.
 */
public enum JobStatus {
    PENDING,
    SUBMITTED,
    PROCESSING,
    SUCCEEDED,
    FAILED;

    public boolean canTransitionTo(JobStatus next) {
        return allowedNext().contains(next);
    }

    /** The ai-service has the job, so it may be working on the video at this moment. */
    public boolean isWithAiService() {
        return this == SUBMITTED || this == PROCESSING;
    }

    private Set<JobStatus> allowedNext() {
        return switch (this) {
            case PENDING -> Set.of(PENDING, SUBMITTED, FAILED);
            case SUBMITTED -> Set.of(PROCESSING, PENDING);
            case PROCESSING -> Set.of(SUCCEEDED, FAILED, PENDING);
            case SUCCEEDED, FAILED -> Set.of();
        };
    }
}
