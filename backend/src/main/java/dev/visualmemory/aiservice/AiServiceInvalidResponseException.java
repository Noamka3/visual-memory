package dev.visualmemory.aiservice;

/**
 * The ai-service answered, but the answer breaks the contract: unexpected status, wrong content
 * type, unreadable or incomplete body, or a body that contradicts the HTTP status.
 */
public final class AiServiceInvalidResponseException extends AiServiceException {

    public AiServiceInvalidResponseException(String message) {
        super(message);
    }
}
