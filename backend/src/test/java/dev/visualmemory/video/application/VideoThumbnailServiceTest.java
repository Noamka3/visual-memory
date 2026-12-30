package dev.visualmemory.video.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.visualmemory.aiservice.AiServiceJob;
import dev.visualmemory.aiservice.AiServiceJobClient;
import dev.visualmemory.aiservice.AiServiceJobStatus;
import dev.visualmemory.aiservice.AiServiceUnavailableException;
import dev.visualmemory.ingestion.domain.IngestionJob;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.ingestion.domain.JobId;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * What {@link VideoThumbnailService} asks, in which order, and when it does nothing. The real database,
 * and several transactions at once, are in {@code VideoThumbnailServiceIntegrationTest}.
 */
class VideoThumbnailServiceTest {

    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07Z");
    private static final Video VIDEO =
            Video.uploaded(VideoId.newId(), new VideoTitle("Lecture"), VideoFormat.MP4, 1, NOW);
    private static final JobId JOB_ID = JobId.newId();
    private static final JobId OTHER_JOB_ID = JobId.newId();
    private static final byte[] JPEG = {1, 2, 3};

    private final AiServiceJobClient aiService = mock(AiServiceJobClient.class);
    private final VideoRepository videos = mock(VideoRepository.class);
    private final IngestionJobRepository jobs = mock(IngestionJobRepository.class);
    private final VideoThumbnailRepository thumbnails = mock(VideoThumbnailRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final VideoThumbnailService service =
            new VideoThumbnailService(aiService, videos, jobs, thumbnails, transactions);

    @BeforeEach
    void aVideoWhoseLatestJobHasAPicture() {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus(true));
        when(videos.findAndLock(VIDEO.id())).thenReturn(Optional.of(VIDEO));
        when(thumbnails.findSourceJob(VIDEO.id())).thenReturn(Optional.empty());
        when(aiService.fetchThumbnail(JOB_ID)).thenReturn(Optional.of(JPEG));
        theLatestJobIs(JOB_ID);
    }

    @AfterEach
    void noTransactionIsLeftOpen() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void downloadsFirstAndThenDecidesAndSavesUnderTheLockOfTheVideo() {
        assertThat(service.transfer(job(true))).isTrue();

        InOrder order = inOrder(aiService, transactions, videos, jobs, thumbnails);
        order.verify(aiService).fetchThumbnail(JOB_ID);
        order.verify(transactions).getTransaction(any());
        order.verify(videos).findAndLock(VIDEO.id());
        order.verify(jobs).findLatestForVideo(VIDEO.id());
        order.verify(thumbnails).save(VIDEO.id(), JOB_ID, JPEG);
        order.verify(transactions).commit(any());
    }

    @Test
    void replacesThePictureOfAnEarlierJob() {
        when(thumbnails.findSourceJob(VIDEO.id())).thenReturn(Optional.of(OTHER_JOB_ID));

        assertThat(service.transfer(job(true))).isTrue();

        verify(thumbnails).save(VIDEO.id(), JOB_ID, JPEG);
    }

    @Test
    void asksNothingIfTheJobHasNoPicture() {
        assertThat(service.transfer(job(false))).isFalse();

        verifyNoInteractions(aiService, videos, jobs, thumbnails, transactions);
    }

    @Test
    void doesNotDownloadAPictureThatIsAlreadyThere() {
        when(thumbnails.findSourceJob(VIDEO.id())).thenReturn(Optional.of(JOB_ID));

        assertThat(service.transfer(job(true))).isFalse();

        verifyNoInteractions(aiService, transactions);
    }

    @Test
    void doesNotDownloadThePictureOfAJobThatIsNotTheLatest() {
        theLatestJobIs(OTHER_JOB_ID);

        assertThat(service.transfer(job(true))).isFalse();

        verifyNoInteractions(aiService, transactions);
    }

    @Test
    void aPictureThatIsGoneAgainLeavesEverythingAsItIs() {
        when(aiService.fetchThumbnail(JOB_ID)).thenReturn(Optional.empty());

        assertThat(service.transfer(job(true))).isFalse();

        verifyNoInteractions(transactions);
        nothingWasChanged();
    }

    @Test
    void aFailedDownloadIsReportedAndLeavesEverythingAsItIs() {
        AiServiceUnavailableException failure = new AiServiceUnavailableException("away");
        when(aiService.fetchThumbnail(JOB_ID)).thenThrow(failure);

        assertThatThrownBy(() -> service.transfer(job(true))).isSameAs(failure);

        verifyNoInteractions(transactions);
        nothingWasChanged();
    }

    /** Whether it was stored is not known then. The next transfer finds out, so nothing is undone here. */
    @Test
    void aFailedCommitIsReported() {
        TransactionSystemException failure = new TransactionSystemException("reply lost");
        doThrow(failure).when(transactions).commit(any());

        assertThatThrownBy(() -> service.transfer(job(true))).isSameAs(failure);

        verify(thumbnails, never()).deleteForVideo(any());
    }

    @Test
    void refusesToRunInATransactionBecauseADownloadWouldKeepItOpen() {
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertThatThrownBy(() -> service.transfer(job(true))).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(aiService, videos, jobs, thumbnails, transactions);
    }

    private void nothingWasChanged() {
        verify(thumbnails, never()).save(any(), any(), any());
        verify(thumbnails, never()).deleteForVideo(any());
    }

    private void theLatestJobIs(JobId jobId) {
        when(jobs.findLatestForVideo(VIDEO.id()))
                .thenReturn(Optional.of(IngestionJob.pendingFor(jobId, VIDEO.id(), NOW)));
    }

    private static AiServiceJob job(boolean hasThumbnail) {
        return new AiServiceJob(
                JOB_ID, VIDEO.id(), AiServiceJobStatus.RUNNING, "evidence", 1000L, hasThumbnail, null);
    }
}
