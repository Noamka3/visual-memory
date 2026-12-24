package dev.visualmemory.ingestion.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import dev.visualmemory.video.domain.VideoId;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class IngestionJobTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final JobId JOB_ID = JobId.newId();
    private static final VideoId VIDEO_ID = VideoId.newId();

    @Test
    void newJobIsPendingAndDueImmediately() {
        IngestionJob job = IngestionJob.pendingFor(JOB_ID, VIDEO_ID, NOW);

        assertThat(job.id()).isEqualTo(JOB_ID);
        assertThat(job.videoId()).isEqualTo(VIDEO_ID);
        assertThat(job.status()).isEqualTo(JobStatus.PENDING);
        assertThat(job.submitAttempts()).isZero();
        assertThat(job.nextAttemptAt()).isEqualTo(NOW);
        assertThat(job.lastError()).isNull();
        assertThat(job.submittedAt()).isNull();
        assertThat(job.createdAt()).isEqualTo(NOW);
        assertThat(job.updatedAt()).isEqualTo(NOW);
    }

    @Test
    void rejectsAPendingJobWithoutANextAttemptTime() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> job(JobStatus.PENDING, 0, null, null, NOW))
                .withMessage("a pending job needs a next attempt time");
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = "PENDING", mode = EnumSource.Mode.EXCLUDE)
    void otherStatusesDoNotNeedANextAttemptTime(JobStatus status) {
        assertThat(submittedJob(status).nextAttemptAt()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"SUBMITTED", "PROCESSING", "SUCCEEDED"})
    void rejectsASubmittedJobWithoutASubmissionTime(JobStatus status) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new IngestionJob(JOB_ID, VIDEO_ID, status, 1, null, null, null, NOW, NOW))
                .withMessage("a " + status + " job needs a submission time");
    }

    @ParameterizedTest
    @EnumSource(value = JobStatus.class, names = {"PENDING", "FAILED"})
    void jobsThatMayNeverHaveBeenSubmittedDoNotNeedASubmissionTime(JobStatus status) {
        // PENDING before its first submission; FAILED straight from PENDING (non-retryable or out of attempts).
        assertThat(job(status, 1, NOW, null, NOW).submittedAt()).isNull();
    }

    @Test
    void aPendingJobMayCarryTheTimeOfAnEarlierSubmission() {
        // SUBMITTED or PROCESSING -> PENDING when the ai-service lost the job (ARCHITECTURE §5.2).
        Instant submitted = NOW.plusSeconds(10);
        Instant backToPending = NOW.plusSeconds(20);
        IngestionJob resubmitted = new IngestionJob(
                JOB_ID, VIDEO_ID, JobStatus.PENDING, 1, backToPending, null, submitted, NOW, backToPending);

        assertThat(resubmitted.submittedAt()).isEqualTo(submitted);
    }

    @Test
    void rejectsNegativeSubmitAttempts() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> job(JobStatus.PENDING, -1, NOW, null, NOW))
                .withMessage("submit attempts must not be negative");
    }

    @Test
    void acceptsALastErrorOfTheMaximumLength() {
        String error = "e".repeat(IngestionJob.MAX_ERROR_LENGTH);
        assertThat(job(JobStatus.FAILED, 1, null, error, NOW).lastError()).isEqualTo(error);
    }

    @Test
    void rejectsALastErrorOverTheMaximumLength() {
        String error = "e".repeat(IngestionJob.MAX_ERROR_LENGTH + 1);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> job(JobStatus.FAILED, 1, null, error, NOW))
                .withMessage("last error must be at most 2000 characters");
    }

    @Test
    void countsLastErrorLengthInCodePoints() {
        String error = "\uD83C\uDFAC".repeat(IngestionJob.MAX_ERROR_LENGTH);
        assertThat(job(JobStatus.FAILED, 1, null, error, NOW).lastError()).isEqualTo(error);
    }

    /** The last error is text from another service, which may quote anything. */
    @Test
    void toStringLeavesOutOnlyTheLastError() {
        String text = job(JobStatus.FAILED, 1, null, "remote text that may quote a title", NOW).toString();

        assertThat(text).doesNotContain("remote text").doesNotContain("lastError");
        for (RecordComponent component : IngestionJob.class.getRecordComponents()) {
            if (!component.getName().equals("lastError")) {
                assertThat(text).contains(component.getName() + "=");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\u0000b", "a\uD800b", "\uDC00"})
    void rejectsALastErrorThePostgresCannotStoreFaithfully(String error) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> job(JobStatus.FAILED, 1, null, error, NOW))
                .withMessage("last error must be valid Unicode text without NUL");
    }

    @Test
    void rejectsAnUpdateTimeBeforeTheCreationTime() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> job(JobStatus.PENDING, 0, NOW, null, NOW.minusNanos(1)))
                .withMessage("updated at must not be before created at");
    }

    @Test
    void rejectsMissingRequiredValues() {
        JobStatus pending = JobStatus.PENDING;
        assertThatNullPointerException()
                .isThrownBy(() -> new IngestionJob(null, VIDEO_ID, pending, 0, NOW, null, null, NOW, NOW));
        assertThatNullPointerException()
                .isThrownBy(() -> new IngestionJob(JOB_ID, null, pending, 0, NOW, null, null, NOW, NOW));
        assertThatNullPointerException()
                .isThrownBy(() -> new IngestionJob(JOB_ID, VIDEO_ID, null, 0, NOW, null, null, NOW, NOW));
        assertThatNullPointerException()
                .isThrownBy(() -> new IngestionJob(JOB_ID, VIDEO_ID, pending, 0, NOW, null, null, null, NOW));
        assertThatNullPointerException()
                .isThrownBy(() -> new IngestionJob(JOB_ID, VIDEO_ID, pending, 0, NOW, null, null, NOW, null));
        assertThatNullPointerException().isThrownBy(() -> new JobId(null));
    }

    private static IngestionJob submittedJob(JobStatus status) {
        return new IngestionJob(JOB_ID, VIDEO_ID, status, 1, null, null, NOW, NOW, NOW);
    }

    private static IngestionJob job(JobStatus status, int attempts, Instant nextAttemptAt, String lastError,
            Instant updatedAt) {
        return new IngestionJob(JOB_ID, VIDEO_ID, status, attempts, nextAttemptAt, lastError, null, NOW, updatedAt);
    }
}
