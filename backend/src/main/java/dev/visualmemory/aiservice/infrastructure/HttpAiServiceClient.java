package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceClient;
import dev.visualmemory.aiservice.AiServiceException;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceLivenessResponse;
import dev.visualmemory.aiservice.AiServiceReadinessResponse;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import java.io.IOException;
import java.util.Set;
import java.util.function.BiFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link AiServiceClient} over HTTP with Spring's {@link RestClient}.
 *
 * <p>Each response is checked in order: HTTP status, JSON content type, bounded body, decodable
 * JSON, and consistency between body and status. Every failure is logged exactly once, with a
 * fixed description only: response bodies (untrusted input) are never logged.
 */
public class HttpAiServiceClient implements AiServiceClient {

    static final String LIVENESS_PATH = "/health";
    static final String READINESS_PATH = "/health/ready";
    static final int MAX_CAUSE_DEPTH = 16;

    /** {@code exchange} closes the response after the function, also when it throws. */
    private static final boolean CLOSE_RESPONSE = true;

    private static final Logger log = LoggerFactory.getLogger(HttpAiServiceClient.class);
    private static final Set<HttpStatusCode> LIVENESS_STATUSES = Set.of(HttpStatus.OK);
    private static final Set<HttpStatusCode> READINESS_STATUSES = Set.of(HttpStatus.OK, HttpStatus.SERVICE_UNAVAILABLE);

    private final RestClient restClient;
    private final BoundedJsonBodyReader bodyReader;

    public HttpAiServiceClient(RestClient restClient, JsonMapper jsonMapper) {
        this.restClient = restClient;
        this.bodyReader = new BoundedJsonBodyReader(jsonMapper);
    }

    @Override
    public AiServiceLivenessResponse checkLiveness() {
        return get(LIVENESS_PATH, LIVENESS_STATUSES, AiServiceLivenessResponse.class,
                AiServiceResponseValidator::validLiveness);
    }

    @Override
    public AiServiceReadinessResponse checkReadiness() {
        return get(READINESS_PATH, READINESS_STATUSES, AiServiceReadinessResponse.class,
                AiServiceResponseValidator::validReadiness);
    }

    private <T> T get(String path, Set<HttpStatusCode> expectedStatuses, Class<T> bodyType,
            BiFunction<HttpStatusCode, T, T> validator) {
        try {
            return restClient.get()
                    .uri(path)
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange((request, response) -> {
                        HttpStatusCode status = response.getStatusCode();
                        requireExpectedStatus(status, expectedStatuses);
                        requireJson(status, response);
                        return validator.apply(status, bodyReader.read(response, bodyType));
                    }, CLOSE_RESPONSE);
        } catch (AiServiceException ex) {
            throw logged(path, ex);
        } catch (RestClientException ex) {
            // Raised before a response was available: connection refused, connect or read timeout.
            throw logged(path, new AiServiceUnavailableException(
                    "AI service unreachable (" + transportFailureType(ex) + ")."));
        }
    }

    private static void requireExpectedStatus(HttpStatusCode status, Set<HttpStatusCode> expected) {
        if (expected.stream().anyMatch(status::isSameCodeAs)) {
            return;
        }
        if (status.is5xxServerError()) {
            throw new AiServiceUnavailableException("AI service returned HTTP " + status.value() + ".");
        }
        throw new AiServiceInvalidResponseException("Invalid AI service response: unexpected HTTP " + status.value() + ".");
    }

    /**
     * A 503 without JSON (e.g. an error page from a proxy in front of the service) carries no
     * readiness contract: it means the service is unavailable. Any other non-JSON answer breaks
     * the contract.
     */
    private static void requireJson(HttpStatusCode status, ClientHttpResponse response) {
        MediaType contentType = response.getHeaders().getContentType();
        if (contentType != null && MediaType.APPLICATION_JSON.isCompatibleWith(contentType)) {
            return;
        }
        if (status.is5xxServerError()) {
            throw new AiServiceUnavailableException("AI service returned HTTP " + status.value() + " without a JSON body.");
        }
        throw new AiServiceInvalidResponseException("Invalid AI service response: content type is not JSON.");
    }

    private static AiServiceException logged(String path, AiServiceException ex) {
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
