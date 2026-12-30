package dev.visualmemory.aiservice;

import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.VideoId;

/**
 * What the ai-service says about one job. Its ids are those that were asked for.
 *
 * @param currentStep  the step that is running, or in which the job failed; {@code null} otherwise
 * @param durationMs   {@code null} until it was measured. It can still change while the job runs
 * @param hasThumbnail whether there was a picture at this moment. It can be replaced or removed later
 * @param error        why the job failed, or {@code null}: text from another service
 */
public record AiServiceJob(
        JobId jobId,
        VideoId videoId,
        AiServiceJobStatus status,
        String currentStep,
        Long durationMs,
        boolean hasThumbnail,
        String error) {

    /** Leaves out the texts of the other service, which may quote anything. */
    @Override
    public String toString() {
        return "AiServiceJob[jobId=" + jobId + ", videoId=" + videoId + ", status=" + status
                + ", durationMs=" + durationMs + ", hasThumbnail=" + hasThumbnail + "]";
    }
}
