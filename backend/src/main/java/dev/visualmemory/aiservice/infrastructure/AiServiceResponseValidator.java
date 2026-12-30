package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceJob;
import dev.visualmemory.aiservice.AiServiceLivenessResponse;
import dev.visualmemory.aiservice.AiServiceReadinessResponse;
import dev.visualmemory.aiservice.ComponentStatus;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

/**
 * Checks that a decoded response is complete, consistent with its HTTP status and about what was
 * asked. A response that contradicts itself is rejected rather than interpreted.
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

    static AiServiceJob validJob(JobId askedJob, VideoId askedVideo, AiServiceJobResponse body) {
        require(body != null, "empty job body");
        require(askedJob.value().equals(body.jobId()), "it is about another job");
        require(askedVideo.value().equals(body.videoId()), "the job belongs to another video");
        require(body.status() != null, "job status missing");
        require(body.durationMs() == null || body.durationMs() > 0, "duration is not positive");
        require(body.hasThumbnail() != null, "it does not say whether there is a thumbnail");
        return new AiServiceJob(askedJob, askedVideo, body.status(), body.currentStep(), body.durationMs(),
                body.hasThumbnail(), body.error());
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
