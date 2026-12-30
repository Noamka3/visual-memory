package dev.visualmemory.aiservice;

/** How far a job is in the ai-service. The names are those of its API. */
public enum AiServiceJobStatus {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED
}
