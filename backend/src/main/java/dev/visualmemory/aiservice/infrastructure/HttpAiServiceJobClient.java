package dev.visualmemory.aiservice.infrastructure;

import dev.visualmemory.aiservice.AiServiceException;
import dev.visualmemory.aiservice.AiServiceInvalidResponseException;
import dev.visualmemory.aiservice.AiServiceJob;
import dev.visualmemory.aiservice.AiServiceJobClient;
import dev.visualmemory.aiservice.AiServiceJobUnknownException;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/**
 * {@link AiServiceJobClient} over HTTP.
 *
 * <p>A {@code 404} alone does not say what is missing, because an address that does not exist is
 * answered with it too. Only the {@code code} of the error answer decides.
 */
final class HttpAiServiceJobClient implements AiServiceJobClient {

    private static final String JOB_PATH = "/v1/index-jobs/{jobId}";
    private static final String THUMBNAIL_PATH = JOB_PATH + "/thumbnail";
    private static final List<MediaType> ACCEPTED_FOR_A_JOB =
            List.of(MediaType.APPLICATION_JSON, MediaType.APPLICATION_PROBLEM_JSON);
    private static final List<MediaType> ACCEPTED_FOR_A_THUMBNAIL =
            List.of(MediaType.IMAGE_JPEG, MediaType.APPLICATION_PROBLEM_JSON);
    private static final String JOB_NOT_FOUND = "JOB_NOT_FOUND";
    private static final String THUMBNAIL_NOT_AVAILABLE = "THUMBNAIL_NOT_AVAILABLE";

    private final AiServiceHttp http;

    HttpAiServiceJobClient(AiServiceHttp http) {
        this.http = http;
    }

    @Override
    public AiServiceJob findJob(JobId jobId, VideoId videoId) {
        Objects.requireNonNull(jobId, "job id is required");
        Objects.requireNonNull(videoId, "video id is required");
        return http.get(JOB_PATH, ACCEPTED_FOR_A_JOB, response -> {
            response.requireStatus(HttpStatus.OK, HttpStatus.NOT_FOUND);
            if (response.hasStatus(HttpStatus.NOT_FOUND)) {
                throw failureOf(response.readProblemCode());
            }
            return AiServiceResponseValidator.validJob(jobId, videoId, response.readJson(AiServiceJobResponse.class));
        }, jobId);
    }

    @Override
    public Optional<byte[]> fetchThumbnail(JobId jobId) {
        Objects.requireNonNull(jobId, "job id is required");
        return http.get(THUMBNAIL_PATH, ACCEPTED_FOR_A_THUMBNAIL, response -> {
            response.requireStatus(HttpStatus.OK, HttpStatus.NOT_FOUND);
            if (response.hasStatus(HttpStatus.OK)) {
                return Optional.of(response.readJpeg());
            }
            String code = response.readProblemCode();
            if (THUMBNAIL_NOT_AVAILABLE.equals(code)) {
                return Optional.empty();
            }
            throw failureOf(code);
        }, jobId);
    }

    /** The code is text from the answer, so it is not repeated. */
    private static AiServiceException failureOf(String problemCode) {
        if (JOB_NOT_FOUND.equals(problemCode)) {
            return new AiServiceJobUnknownException("AI service does not know the job.");
        }
        return new AiServiceInvalidResponseException(
                "Invalid AI service response: HTTP 404 with an unexpected problem code.");
    }
}
