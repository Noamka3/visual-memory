package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.TestVideoContent.mp4;
import static dev.visualmemory.video.application.VideoUploadValidator.PREFIX_BYTES;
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

import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.support.LogEvents;
import dev.visualmemory.video.application.TestVideoContent.TrackingStream;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoRepository;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * The branches of {@link UploadVideoService} that a real database cannot easily produce: a joined
 * transaction, a failing rollback, an {@link Error}. The integration test covers the rest.
 */
@ExtendWith(OutputCaptureExtension.class)
class UploadVideoServiceTest {

    /** Stands for a database value or a path in an exception message, which must never be logged. */
    private static final String MARKER = "MARKER-3e9b";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-03-04T05:06:07Z"), ZoneOffset.UTC);
    private static final long LIMIT = 1024L * 1024;

    private final VideoFileStorage storage = mock(VideoFileStorage.class);
    private final VideoRepository videos = mock(VideoRepository.class);
    private final IngestionJobRepository jobs = mock(IngestionJobRepository.class);
    private final FolderRepository folders = mock(FolderRepository.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final UploadVideoService service = new UploadVideoService(
            new VideoUploadValidator(), storage, videos, jobs, folders, transactionManager, CLOCK, LIMIT);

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

        service.upload("Lecture", "video/mp4", callerStream, null);

        verify(storage).store(any(StorageKey.class), any(InputStream.class), eq(LIMIT));
        verify(transactionManager).commit(newTransaction);
        assertThat(callerStream.closed).isFalse();
    }

    @Test
    void aJoinedTransactionIsCompletedWithoutWritingOrCommittingAndTheFileIsDeleted() {
        TransactionStatus joined = new SimpleTransactionStatus(false);
        when(transactionManager.getTransaction(any(TransactionDefinition.class))).thenReturn(joined);

        assertThatThrownBy(this::upload)
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("upload must run in its own new transaction");

        verifyNoInteractions(videos, jobs);
        verify(transactionManager).rollback(joined);
        verify(transactionManager, never()).commit(any());
        verify(storage).delete(any(StorageKey.class));
    }

    @Test
    void aFailedRollbackIsAddedToTheOriginalFailureAndTheFileIsKept(CapturedOutput output) {
        IllegalStateException insertFailure = new IllegalStateException(MARKER);
        TransactionSystemException rollbackFailure = new TransactionSystemException(MARKER);
        doThrow(insertFailure).when(videos).add(any(Video.class));
        doThrow(rollbackFailure).when(transactionManager).rollback(newTransaction);

        assertThatThrownBy(this::upload)
                .isSameAs(insertFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(rollbackFailure));

        verify(transactionManager, never()).commit(any());
        verify(storage, never()).delete(any());
        assertLoggedOnce(output, "WARN", "Upload failed and its rollback failed with "
                + "org.springframework.transaction.TransactionSystemException; stored file "
                + addedVideo().storageKey() + " kept");
    }

    @Test
    void anErrorBeforeTheCommitRollsBackDeletesTheFileAndIsRethrownUnchanged() {
        StackOverflowError error = new StackOverflowError("simulated");
        doThrow(error).when(jobs).add(any());

        assertThatThrownBy(this::upload).isSameAs(error);

        verify(transactionManager).rollback(newTransaction);
        verify(storage).delete(any(StorageKey.class));
    }

    @Test
    void aFailedCommitIsNeverFollowedByARollbackOrADelete(CapturedOutput output) {
        doThrow(new TransactionSystemException(MARKER)).when(transactionManager).commit(newTransaction);

        assertThatThrownBy(this::upload)
                .isExactlyInstanceOf(VideoUploadOutcomeUnknownException.class);

        verify(transactionManager, never()).rollback(any());
        verify(storage, never()).delete(any());
        assertLoggedOnce(output, "WARN", "Upload of video " + addedVideo().id().value() + ": commit failed with "
                + "org.springframework.transaction.TransactionSystemException; outcome unknown, stored file kept");
    }

    @Test
    void anErrorFromTheRollbackIsAddedToTheOriginalFailureAndTheFileIsKept(CapturedOutput output) {
        IllegalStateException insertFailure = new IllegalStateException(MARKER);
        StackOverflowError rollbackError = new StackOverflowError(MARKER);
        doThrow(insertFailure).when(videos).add(any(Video.class));
        doThrow(rollbackError).when(transactionManager).rollback(newTransaction);

        assertThatThrownBy(this::upload)
                .isSameAs(insertFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(rollbackError));

        verify(storage, never()).delete(any());
        assertLoggedOnce(output, "WARN", "Upload failed and its rollback failed with java.lang.StackOverflowError; "
                + "stored file " + addedVideo().storageKey() + " kept");
    }

    @Test
    void anErrorFromTheDeleteIsAddedToTheOriginalFailure(CapturedOutput output) {
        IllegalStateException insertFailure = new IllegalStateException(MARKER);
        StackOverflowError deleteError = new StackOverflowError(MARKER);
        doThrow(insertFailure).when(videos).add(any(Video.class));
        doThrow(deleteError).when(storage).delete(any(StorageKey.class));

        assertThatThrownBy(this::upload)
                .isSameAs(insertFailure)
                .satisfies(failure -> assertThat(failure.getSuppressed()).containsExactly(deleteError));

        assertLoggedOnce(output, "ERROR", "Upload failed and its stored file " + addedVideo().storageKey()
                + " could not be deleted: java.lang.StackOverflowError");
    }

    @Test
    void anErrorFromTheCommitPropagatesAndKeepsTheFile(CapturedOutput output) {
        OutOfMemoryError error = new OutOfMemoryError(MARKER);
        doThrow(error).when(transactionManager).commit(newTransaction);

        assertThatThrownBy(this::upload).isSameAs(error);

        verify(transactionManager, never()).rollback(any());
        verify(storage, never()).delete(any());
        assertLoggedOnce(output, "WARN", "Upload of video " + addedVideo().id().value()
                + ": commit failed with java.lang.OutOfMemoryError; outcome unknown, stored file kept");
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsAnUploadLimitBelowOneByte(long limit) {
        assertThatThrownBy(() -> new UploadVideoService(
                new VideoUploadValidator(), storage, videos, jobs, folders, transactionManager, CLOCK, limit))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("max upload size must be at least 1 byte");
    }

    private UploadedVideo upload() {
        return service.upload("Lecture", "video/mp4", new TrackingStream(content), null);
    }

    private Video addedVideo() {
        ArgumentCaptor<Video> video = ArgumentCaptor.forClass(Video.class);
        verify(videos).add(video.capture());
        return video.getValue();
    }

    /** Exactly one event of the service, with no exception message in any of the output. */
    private static void assertLoggedOnce(CapturedOutput output, String level, String message) {
        LogEvents logs = LogEvents.of(output);
        assertThat(logs.from(UploadVideoService.class)).singleElement().satisfies(event -> {
            assertThat(event.level()).isEqualTo(level);
            assertThat(event.message()).isEqualTo(message);
        });
        assertThat(logs.text()).doesNotContain(MARKER);
    }
}
