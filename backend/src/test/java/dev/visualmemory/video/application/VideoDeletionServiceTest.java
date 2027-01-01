package dev.visualmemory.video.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.visualmemory.ingestion.domain.IngestionJobRepository;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * When {@link VideoDeletionService} deletes the file, and what a failure leaves behind. The real
 * database and the real file are in {@code VideoDeletionHttpTest}.
 */
@ExtendWith(OutputCaptureExtension.class)
class VideoDeletionServiceTest {

    private static final Video VIDEO = Video.uploaded(
            VideoId.newId(), new VideoTitle("Lecture"), VideoFormat.MP4, 1, Instant.parse("2026-03-04T05:06:07Z"));

    private final VideoRepository videos = mock(VideoRepository.class);
    private final IngestionJobRepository jobs = mock(IngestionJobRepository.class);
    private final VideoThumbnailRepository thumbnails = mock(VideoThumbnailRepository.class);
    private final VideoFileStorage storage = mock(VideoFileStorage.class);
    private final InMemoryUnattachedFiles notes = new InMemoryUnattachedFiles();
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final VideoDeletionService service = new VideoDeletionService(
            videos, jobs, thumbnails, new VideoFiles(storage, notes), transactions);

    @BeforeEach
    void theVideoExists() {
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus(true));
        when(videos.findAndLock(VIDEO.id())).thenReturn(Optional.of(VIDEO));
        when(jobs.findLatestForVideo(VIDEO.id())).thenReturn(Optional.empty());
    }

    @Test
    void deletesTheFileOnlyAfterTheRowsAreCommitted() {
        service.delete(VIDEO.id());

        InOrder order = inOrder(thumbnails, jobs, videos, transactions, storage);
        order.verify(thumbnails).deleteForVideo(VIDEO.id());
        order.verify(jobs).deleteAllForVideo(VIDEO.id());
        order.verify(videos).delete(VIDEO.id());
        order.verify(transactions).commit(any());
        order.verify(storage).delete(VIDEO.storageKey());
        assertThat(notes.notes).isEmpty();
    }

    /** If the backend is killed now, this note is what the next start finds. */
    @Test
    void theNoteAboutTheFileIsPartOfTheTransaction() {
        doAnswer(commit -> {
            assertThat(notes.isToBeDeleted(VIDEO.storageKey())).isTrue();
            return null;
        }).when(transactions).commit(any());

        service.delete(VIDEO.id());

        verify(transactions).commit(any());
    }

    @Test
    void afterAnUnknownCommitTheFileStaysAndTheVideoIsNamedInTheLog(CapturedOutput output) {
        TransactionSystemException failure = new TransactionSystemException("MARKER");
        doThrow(failure).when(transactions).commit(any());

        assertThatThrownBy(() -> service.delete(VIDEO.id())).isSameAs(failure);

        verifyNoInteractions(storage);
        assertThat(output).contains(VIDEO.id().value().toString(), TransactionSystemException.class.getName())
                .doesNotContain("MARKER");
    }

    @Test
    void aRefusalIsNotLoggedAsAFailure(CapturedOutput output) {
        when(videos.findAndLock(VIDEO.id())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.delete(VIDEO.id())).isInstanceOf(VideoNotFoundException.class);

        verifyNoInteractions(storage);
        assertThat(notes.notes).isEmpty();
        assertThat(output).doesNotContain(VIDEO.id().value().toString());
    }

    @Test
    void aFileThatCannotBeDeletedIsLoggedAndTheVideoStaysDeleted(CapturedOutput output) {
        doThrow(new VideoStorageException("MARKER")).when(storage).delete(VIDEO.storageKey());

        service.delete(VIDEO.id());

        assertThat(output).contains(VIDEO.storageKey().toString(), VideoStorageException.class.getName())
                .doesNotContain("MARKER");
        assertThat(notes.isToBeDeleted(VIDEO.storageKey())).as("the next start tries again").isTrue();
    }
}
