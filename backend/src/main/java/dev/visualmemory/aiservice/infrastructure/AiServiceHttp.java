package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceException;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Sends requests to the ai-service with Spring's {@link RestClient}, for the clients of this package.
 * They decide what an answer means; this class makes sure that every answer is closed and every
 * failure is an {@link AiServiceException}, logged exactly once with a fixed description only:
 * response bodies (untrusted input) are never logged.
 */
final class AiServiceHttp {

    static final int MAX_CAUSE_DEPTH = 16;

    /** {@code exchange} closes the response after the function, also when it throws. */
    private static final boolean CLOSE_RESPONSE = true;

    private static final Logger log = LoggerFactory.getLogger(AiServiceHttp.class);

    private final RestClient restClient;

    AiServiceHttp(RestClient restClient) {
        this.restClient = restClient;
    }

    /**
     * Calls {@code GET} and hands the answer to {@code reader}, whatever its status is.
     *
     * @param pathTemplate  the path, with names in braces for its variable parts. Spring's metrics keep
     *                      one entry for each template, so an id must not be written into it
     * @param pathVariables are logged if the call fails, so they must hold nothing private
     */
    <T> T get(String pathTemplate, List<MediaType> accepted, Function<AiServiceResponse, T> reader,
            Object... pathVariables) {
        try {
            return restClient.get()
                    .uri(pathTemplate, pathVariables)
                    .accept(accepted.toArray(MediaType[]::new))
                    .exchange((request, response) -> {
                        // Closed here, before Spring does it: Spring first reads what is left of an open
                        // body, and a refused body can be endless.
                        try (InputStream body = response.getBody()) {
                            return reader.apply(
                                    new AiServiceResponse(response.getStatusCode(), response.getHeaders(), body));
                        }
                    }, CLOSE_RESPONSE);
        } catch (AiServiceException ex) {
            throw logged(ex, pathTemplate, pathVariables);
        } catch (RestClientException ex) {
            // Raised before a response was available: connection refused, connect or read timeout.
            throw logged(new AiServiceUnavailableException(
                    "AI service unreachable (" + transportFailureType(ex) + ")."), pathTemplate, pathVariables);
        } catch (IllegalArgumentException ex) {
            // A header that is no number or no content type, for example. The exception quotes it.
            throw logged(new AiServiceInvalidResponseException(
                    "Invalid AI service response: unreadable headers."), pathTemplate, pathVariables);
        }
    }

    private static AiServiceException logged(AiServiceException ex, String pathTemplate, Object... pathVariables) {
        String path = UriComponentsBuilder.fromPath(pathTemplate).buildAndExpand(pathVariables).toUriString();
        log.warn("AI service call {} failed: {}", path, ex.getMessage());
        return ex;
    }

    /**
     * The outermost I/O failure is the most specific description (e.g. HttpConnectTimeoutException
     * wraps a ConnectException). The walk is depth-limited, so even a cyclic cause chain terminates.
     */
    static String transportFailureType(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof IOException) {
                return current.getClass().getSimpleName();
            }
            current = current.getCause();
        }
        return failure.getClass().getSimpleName();
    }
}
