package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.VideoUploadValidator.PREFIX_BYTES;
import static dev.visualmemory.video.application.VideoUploadValidatorTest.mp4;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.application.VideoUploadValidatorTest.TrackingStream;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoRepository;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * The branches of {@link UploadVideoService} that a real database cannot easily produce: a joined
 * transaction, a failing rollback, an {@link Error}. The integration test covers the rest.
 */
class UploadVideoServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-03-04T05:06:07Z"), ZoneOffset.UTC);
    private static final long LIMIT = 1024L * 1024;

    private final VideoFileStorage storage = mock(VideoFileStorage.class);
    private final VideoRepository videos = mock(VideoRepository.class);
    private final IngestionJobRepository jobs = mock(IngestionJobRepository.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final UploadVideoService service = new UploadVideoService(
            new VideoUploadValidator(), storage, videos, jobs, transactionManager, CLOCK, LIMIT);

    private final TransactionStatus newTransaction = new SimpleTransactionStatus(true);
    private final byte[] content = mp4(PREFIX_BYTES + 10);

    @BeforeEach
    void storeAndBeginSucceed() {
        when(storage.store(any(StorageKey.class), any(InputStream.class), anyLong())).thenReturn((long) content.length);
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenReturn(newTransaction);
    }

    @Test
    void passesTheConfiguredLimitToTheStorageAndNeverClosesTheCallersStream() {
        TrackingStream callerStream = new TrackingStream(content);

        service.upload("Lecture", "video/mp4", callerStream);

        verify(storage).store(any(StorageKey.class), any(InputStream.class), eq(LIMIT));
        verify(transactionManager).commit(newTransaction);
        assertThat(callerStream.closed).isFalse();
    }

    @Test
    void aJoinedTransactionIsCompletedWithoutWritingOrCommittingAndTheFileIsDeleted() {
        TransactionStatus joined = new SimpleTransactionStatus(false);
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenReturn(joined);

        assertThatThrownBy(() -> service.upload("Lecture", "video/mp4", new TrackingStream(content)))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("upload must run in its own new transaction");

        verifyNoInteractions(videos, jobs);
        verify(transactionManager).rollback(joined);
        verify(transactionManager, never()).commit(any());
        verify(storage).delete(any(StorageKey.class));
    }

    @Test
    void aFailedRollbackIsAddedToTheOriginalFailureAndTheFileIsKept() {
        IllegalStateException insertFailure = new IllegalStateException("simulated insert failure");
        TransactionSystemException rollbackFailure = new TransactionSystemException("simulated rollback failure");
        doThrow(insertFailure).when(videos).add(any(Video.class));
        doThrow(rollbackFailure).when(transactionManager).rollback(newTransaction);

        assertThatThrownBy(() -> service.upload("Lecture", "video/mp4", new TrackingStream(content)))
                .isSameAs(insertFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(rollbackFailure));

        verify(transactionManager, never()).commit(any());
        verify(storage, never()).delete(any());
    }

    @Test
    void anErrorBeforeTheCommitRollsBackDeletesTheFileAndIsRethrownUnchanged() {
        StackOverflowError error = new StackOverflowError("simulated");
        doThrow(error).when(jobs).add(any());

        assertThatThrownBy(() -> service.upload("Lecture", "video/mp4", new TrackingStream(content))).isSameAs(error);

        verify(transactionManager).rollback(newTransaction);
        verify(storage).delete(any(StorageKey.class));
    }

    @Test
    void aFailedCommitIsNeverFollowedByARollbackOrADelete() {
        doThrow(new TransactionSystemException("simulated")).when(transactionManager).commit(newTransaction);

        assertThatThrownBy(() -> service.upload("Lecture", "video/mp4", new TrackingStream(content)))
                .isExactlyInstanceOf(VideoUploadOutcomeUnknownException.class);

        verify(transactionManager, never()).rollback(any());
        verify(storage, never()).delete(any());
    }

    @Test
    void anErrorFromTheRollbackIsAddedToTheOriginalFailureAndTheFileIsKept() {
        IllegalStateException insertFailure = new IllegalStateException("simulated insert failure");
        StackOverflowError rollbackError = new StackOverflowError("simulated");
        doThrow(insertFailure).when(videos).add(any(Video.class));
        doThrow(rollbackError).when(transactionManager).rollback(newTransaction);

        assertThatThrownBy(() -> service.upload("Lecture", "video/mp4", new TrackingStream(content)))
                .isSameAs(insertFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(rollbackError));

        verify(storage, never()).delete(any());
    }

    @Test
    void anErrorFromTheDeleteIsAddedToTheOriginalFailure() {
        IllegalStateException insertFailure = new IllegalStateException("simulated insert failure");
        StackOverflowError deleteError = new StackOverflowError("simulated");
        doThrow(insertFailure).when(videos).add(any(Video.class));
        doThrow(deleteError).when(storage).delete(any(StorageKey.class));

        assertThatThrownBy(() -> service.upload("Lecture", "video/mp4", new TrackingStream(content)))
                .isSameAs(insertFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(deleteError));
    }

    @Test
    void anErrorFromTheCommitPropagatesAndKeepsTheFile() {
        OutOfMemoryError error = new OutOfMemoryError("simulated");
        doThrow(error).when(transactionManager).commit(newTransaction);

        assertThatThrownBy(() -> service.upload("Lecture", "video/mp4", new TrackingStream(content))).isSameAs(error);

        verify(transactionManager, never()).rollback(any());
        verify(storage, never()).delete(any());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsAnUploadLimitBelowOneByte(long limit) {
        assertThatThrownBy(() -> new UploadVideoService(
                new VideoUploadValidator(), storage, videos, jobs, transactionManager, CLOCK, limit))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("max upload size must be at least 1 byte");
    }
}
