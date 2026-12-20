package dev.visualmemory.aiservice;

/** The ai-service could not be reached in time: connection failure, timeout or a server error. */
public final class AiServiceUnavailableException extends AiServiceException {

    public AiServiceUnavailableException(String message) {
        super(message);
    }
}
