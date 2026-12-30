package dev.visualmemory.aiservice;

/**
 * Base type for ai-service communication failures.
 *
 * <p>Messages are fixed, safe descriptions (HTTP status, exception type). They never contain
 * response bodies, which are untrusted, and no underlying exception is attached as the cause,
 * because client exceptions can embed response bodies in their own messages.
 */
public abstract sealed class AiServiceException extends RuntimeException
        permits AiServiceUnavailableException, AiServiceInvalidResponseException, AiServiceJobUnknownException {

    protected AiServiceException(String message) {
        super(message);
    }
}
