package dev.visualmemory.aiservice;

import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;
import java.util.Optional;

/**
 * Port to the jobs of the internal ai-service API. Implementations bound the time and the size of
 * every answer, and never try again by themselves.
 *
 * <p>Both methods throw:
 * <ul>
 *   <li>{@link AiServiceJobUnknownException} if the ai-service has no such job;</li>
 *   <li>{@link AiServiceUnavailableException} if it cannot be reached in time or has a problem:
 *       trying again later may help;</li>
 *   <li>{@link AiServiceInvalidResponseException} if its answer breaks the contract.</li>
 * </ul>
 */
public interface AiServiceJobClient {

    /** @param videoId the video that the job belongs to; an answer about another one is invalid */
    AiServiceJob findJob(JobId jobId, VideoId videoId);

    /**
     * The picture that the ai-service has chosen for the video: at most 1,000,000 bytes that begin and
     * end like a JPEG. That does not prove that the picture between them is valid.
     *
     * @return empty if there is no picture: not yet, not any more, or never. This can also happen right
     *         after {@link AiServiceJob#hasThumbnail()} was {@code true}
     */
    Optional<byte[]> fetchThumbnail(JobId jobId);
}
