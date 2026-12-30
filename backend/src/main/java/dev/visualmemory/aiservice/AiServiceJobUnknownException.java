package dev.visualmemory.aiservice;

/** The ai-service answered that it has no such job. An address that does not exist is not reported like this. */
public final class AiServiceJobUnknownException extends AiServiceException {

    public AiServiceJobUnknownException(String message) {
        super(message);
    }
}
