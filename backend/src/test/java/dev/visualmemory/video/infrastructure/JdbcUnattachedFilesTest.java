package dev.visualmemory.video.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.support.TestcontainersConfiguration;
import dev.visualmemory.support.UnreachableAiServiceConfiguration;
import dev.visualmemory.video.application.UnattachedFiles;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

/** The rules of the notes against an isolated PostgreSQL, also when two transactions meet at one note. */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class JdbcUnattachedFilesTest {

    @Autowired
    private UnattachedFiles notes;

    @Autowired
    private VideoRepository videos;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private TransactionTemplate transaction;

    private final Video video = Video.uploaded(VideoId.newId(), new VideoTitle("Lecture"), VideoFormat.MP4, 1,
            Instant.parse("2026-03-04T05:06:07Z"));
    private final StorageKey key = video.storageKey();

    @BeforeEach
    @AfterEach
    void emptyTables() {
        jdbc.sql("delete from videos").update();
        jdbc.sql("delete from unattached_files").update();
    }

    @Test
    void anUploadIsNotedUntilItsVideoIsSaved() {
        notes.addUpload(key);
        assertThat(state()).isEqualTo("UPLOADING");
        assertThat(notes.findAll()).containsExactly(key);
        assertThat(notes.isToBeDeleted(key)).isFalse();

        assertThat(completeUpload()).isTrue();

        assertThat(notes.findAll()).isEmpty();
    }

    @Test
    void anUploadThatWasGivenUpCannotBeCompleted() {
        notes.addUpload(key);
        notes.giveUpUpload(key);

        assertThat(completeUpload()).isFalse();

        assertThat(notes.isToBeDeleted(key)).isTrue();
    }

    @Test
    void aCompletedUploadCannotBeGivenUp() {
        notes.addUpload(key);
        completeUpload();

        notes.giveUpUpload(key);

        assertThat(notes.findAll()).isEmpty();
        assertThat(notes.isToBeDeleted(key)).isFalse();
    }

    @Test
    void onlyADeletionCanBeRemovedAsOne() {
        notes.addUpload(key);
        notes.removeDeletion(key);
        assertThat(state()).isEqualTo("UPLOADING");

        notes.giveUpUpload(key);
        notes.removeDeletion(key);
        assertThat(notes.findAll()).isEmpty();
    }

    /** These two decide about a video, so they must share the fate of its rows. */
    @Test
    void aVideoIsSavedAndDeletedOnlyTogetherWithTheNote() {
        assertThatThrownBy(() -> notes.completeUpload(key)).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> notes.addDeletion(key)).isInstanceOf(IllegalTransactionStateException.class);

        transaction.executeWithoutResult(status -> {
            notes.addDeletion(key);
            status.setRollbackOnly();
        });
        assertThat(notes.findAll()).isEmpty();
    }

    /** A transaction could still be rolled back after the file is gone. */
    @Test
    void whetherToDeleteIsNeverAskedInsideATransaction() {
        assertThatThrownBy(() -> transaction.execute(status -> notes.isToBeDeleted(key)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    /** No code does this. If a backup or a person did, the video would keep its file. */
    @Test
    void aFileThatAVideoRefersToIsNeverToBeDeleted() {
        videos.add(video);
        transaction.executeWithoutResult(status -> notes.addDeletion(key));

        assertThat(notes.isToBeDeleted(key)).isFalse();
    }

    @Test
    void givingUpWaitsForACommitThatIsRunningAndThenChangesNothing() throws Exception {
        notes.addUpload(key);
        CompletableFuture<Void> givingUp = transaction.execute(status -> {
            notes.completeUpload(key);
            CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> notes.giveUpUpload(key));
            assertThatThrownBy(() -> waiting.get(500, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            return waiting;
        });

        givingUp.get(10, TimeUnit.SECONDS);

        assertThat(notes.findAll()).isEmpty();
        assertThat(notes.isToBeDeleted(key)).isFalse();
    }

    /** The recovery at the start must not wait for ever. The note then stays for the next start. */
    @Test
    void givingUpEndsWithAnErrorIfTheOtherTransactionDoesNotEnd() {
        notes.addUpload(key);

        transaction.executeWithoutResult(status -> {
            notes.completeUpload(key);
            CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> notes.giveUpUpload(key));
            assertThatThrownBy(() -> waiting.get(20, TimeUnit.SECONDS)).hasCauseInstanceOf(DataAccessException.class);
            status.setRollbackOnly();
        });

        assertThat(state()).isEqualTo("UPLOADING");
    }

    /** A backend whose storage is no longer the one of the database. */
    @Test
    void aNoteAboutAnotherStorageIsRefused() {
        UnattachedFiles ofAnotherStorage = new JdbcUnattachedFiles(jdbc, new StorageId(UUID.randomUUID()));

        assertThatThrownBy(() -> ofAnotherStorage.addUpload(key)).isInstanceOf(DataAccessException.class);

        assertThat(notes.findAll()).isEmpty();
    }

    private boolean completeUpload() {
        return Boolean.TRUE.equals(transaction.execute(status -> notes.completeUpload(key)));
    }

    private String state() {
        return jdbc.sql("select state from unattached_files where storage_key = :key").param("key", key.value())
                .query(String.class).single();
    }
}
