package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceLivenessResponse;
import dev.visualmemory.aiservice.AiServiceReadinessResponse;
import dev.visualmemory.aiservice.ComponentStatus;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

/**
 * Checks that a decoded health response is complete and consistent with its HTTP status.
 * A response that contradicts itself is rejected rather than interpreted.
 */
final class AiServiceResponseValidator {

    private AiServiceResponseValidator() {
    }

    static AiServiceLivenessResponse validLiveness(HttpStatusCode httpStatus, AiServiceLivenessResponse body) {
        require(body != null, "empty liveness body");
        require(body.status() != null, "liveness status missing");
        require(body.service() != null && !body.service().isBlank(), "liveness service name missing");
        require(httpStatus.isSameCodeAs(HttpStatus.OK) && body.status() == ComponentStatus.UP,
                "liveness status contradicts HTTP " + httpStatus.value());
        return body;
    }

    static AiServiceReadinessResponse validReadiness(HttpStatusCode httpStatus, AiServiceReadinessResponse body) {
        require(body != null, "empty readiness body");
        require(body.status() != null, "readiness status missing");
        require(body.checks() != null && !body.checks().isEmpty(), "readiness checks missing");
        for (Map.Entry<String, ComponentStatus> check : body.checks().entrySet()) {
            require(check.getKey() != null && !check.getKey().isBlank(), "readiness check without a name");
            require(check.getValue() != null, "readiness check without a status");
        }
        require(body.status() == aggregate(body.checks()), "readiness status contradicts its checks");
        ComponentStatus expectedForHttp = httpStatus.isSameCodeAs(HttpStatus.OK) ? ComponentStatus.UP : ComponentStatus.DOWN;
        require(body.status() == expectedForHttp, "readiness status contradicts HTTP " + httpStatus.value());
        return body;
    }

    private static ComponentStatus aggregate(Map<String, ComponentStatus> checks) {
        return checks.values().stream().allMatch(ComponentStatus.UP::equals) ? ComponentStatus.UP : ComponentStatus.DOWN;
    }

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new AiServiceInvalidResponseException("Invalid AI service response: " + problem + ".");
        }
    }
}
