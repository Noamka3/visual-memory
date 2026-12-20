package dev.visualmemory.aiservice;

/** Port to the internal ai-service API. Implementations bound every call with timeouts. */
public interface AiServiceClient {

    /**
     * Calls {@code GET /health}.
     *
     * @return the validated liveness response; its status is always {@link ComponentStatus#UP}
     * @throws AiServiceUnavailableException if the service cannot be reached in time
     * @throws AiServiceInvalidResponseException if the response breaks the contract
     */
    AiServiceLivenessResponse checkLiveness();

    /**
     * Calls {@code GET /health/ready}. A {@code 503} with a consistent body is a valid answer
     * and is returned as a response whose status is {@link ComponentStatus#DOWN}.
     *
     * @throws AiServiceUnavailableException if the service cannot be reached in time
     * @throws AiServiceInvalidResponseException if the response breaks the contract
     */
    AiServiceReadinessResponse checkReadiness();
}
