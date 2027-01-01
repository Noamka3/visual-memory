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
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Which directory a database accepts at the start, with an isolated PostgreSQL and real directories. */
@SpringBootTest
@Import({TestcontainersConfiguration.class, UnreachableAiServiceConfiguration.class})
class StorageBindingTest {

    private static final Instant NOW = Instant.parse("2026-03-04T05:06:07Z");

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private TransactionTemplate transaction;

    @Autowired
    private VideoRepository videos;

    @Autowired
    private UnattachedFiles notes;

    @Autowired
    private StorageId idOfTheApplication;

    @TempDir
    private Path root;

    @TempDir
    private Path otherRoot;

    @BeforeEach
    void theDatabaseHasNoStorageYet() {
        emptyTables();
    }

    /** Other test classes use the same application and database. */
    @AfterEach
    void theStorageOfTheApplicationIsBack() {
        emptyTables();
        jdbc.sql("insert into video_storage (id) values (:id)").param("id", idOfTheApplication.value()).update();
    }

    private void emptyTables() {
        jdbc.sql("delete from videos").update();
        jdbc.sql("delete from unattached_files").update();
        jdbc.sql("delete from video_storage").update();
    }

    @Test
    void theFirstStartGivesBothTheSameIdentifier() {
        StorageId id = binding(root).check();

        assertThat(idInDatabase()).isEqualTo(id.value());
        assertThat(root.resolve(".storage-id")).hasContent(id.value().toString());
        assertThat(root).isDirectoryNotContaining("glob:**.new");
    }

    @Test
    void laterStartsChangeNothing() {
        StorageId id = binding(root).check();

        assertThat(binding(root).check()).isEqualTo(id);
        assertThat(idInDatabase()).isEqualTo(id.value());
    }

    /** The file was written, and then the backend was stopped before the database had the identifier. */
    @Test
    void aNewDatabaseTakesTheIdentifierOfTheDirectory() {
        StorageId id = new StorageIdFile(root).create();

        assertThat(binding(root).check()).isEqualTo(id);
        assertThat(idInDatabase()).isEqualTo(id.value());
    }

    @Test
    void withoutVideosTheDatabaseMayMoveToAnotherDirectory() {
        binding(root).check();
        StorageId other = new StorageIdFile(otherRoot).create();

        assertThat(binding(otherRoot).check()).isEqualTo(other);
        assertThat(idInDatabase()).isEqualTo(other.value());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void withVideosNoOtherDirectoryIsAccepted(boolean otherHasAnIdentifier) throws IOException {
        StorageId id = binding(root).check();
        videos.add(newVideo());
        if (otherHasAnIdentifier) {
            new StorageIdFile(otherRoot).create();
        }
        List<Path> before = contentOf(otherRoot);

        assertThatThrownBy(() -> binding(otherRoot).check())
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith(otherHasAnIdentifier
                        ? "VIDEO_STORAGE_DIR (app.video-storage.dir) is the storage directory of another database."
                        : "VIDEO_STORAGE_DIR (app.video-storage.dir) has no file '.storage-id'.")
                .hasMessageNotContaining(otherRoot.toString());

        assertThat(idInDatabase()).isEqualTo(id.value());
        assertThat(contentOf(otherRoot)).isEqualTo(before);
        assertThat(binding(root).check()).as("the right directory is still accepted").isEqualTo(id);
    }

    /** The disk may be back tomorrow, and with it the file that is still to be deleted. */
    @Test
    void withANoteNoOtherDirectoryIsAccepted() {
        StorageId id = binding(root).check();
        new JdbcUnattachedFiles(jdbc, id).addUpload(StorageKey.forVideo(VideoId.newId(), VideoFormat.MP4));

        assertThatThrownBy(() -> binding(otherRoot).check()).isExactlyInstanceOf(IllegalStateException.class);

        assertThat(idInDatabase()).isEqualTo(id.value());
    }

    /** The backend before may still have a deletion that PostgreSQL is committing. The recovery needs its note. */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theCheckWaitsForADeletionThatIsStillBeingCommitted() throws Exception {
        StorageId id = binding(root).check();
        UnattachedFiles ofTheBackendBefore = new JdbcUnattachedFiles(jdbc, id);
        StorageKey key = StorageKey.forVideo(VideoId.newId(), VideoFormat.MP4);

        CompletableFuture<StorageId> nextStart = transaction.execute(status -> {
            jdbc.sql("insert into unattached_files (storage_key, storage_id, state) values (:key, :id, 'TO_DELETE')")
                    .param("key", key.value()).param("id", id.value()).update();
            CompletableFuture<StorageId> waiting = CompletableFuture.supplyAsync(() -> binding(root).check());
            assertThatThrownBy(() -> waiting.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            return waiting;
        });

        assertThat(nextStart.get(10, TimeUnit.SECONDS)).isEqualTo(id);
        assertThat(ofTheBackendBefore.findAll()).containsExactly(key);
    }

    /** For example if the connection of the backend before was cut and PostgreSQL has not noticed yet. */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void theCheckDoesNotWaitForEver() {
        binding(root).check();

        transaction.executeWithoutResult(status -> {
            jdbc.sql("select id from video_storage for key share").query(UUID.class).single();
            CompletableFuture<StorageId> nextStart = CompletableFuture.supplyAsync(() -> binding(root).check());
            assertThatThrownBy(() -> nextStart.get(30, TimeUnit.SECONDS))
                    .cause()
                    .isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("The database could not be reserved for the start.");
        });
    }

    /** An update from a version without identifiers. */
    @Test
    void theFirstStartWithExistingVideosNeedsAtLeastOneOfTheirFiles() throws IOException {
        Video withFile = newVideo();
        videos.add(withFile);
        videos.add(newVideo());

        assertThatThrownBy(() -> binding(otherRoot).check())
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("VIDEO_STORAGE_DIR (app.video-storage.dir) holds none of the videos");
        assertThat(contentOf(otherRoot)).isEmpty();
        assertThat(jdbc.sql("select count(*) from video_storage").query(Long.class).single()).isZero();

        Files.createDirectory(root.resolve("videos"));
        Files.createFile(root.resolve(withFile.storageKey().value()));
        assertThat(binding(root).check().value()).isEqualTo(idInDatabase());
    }

    /** A restore of both parts from the same date. */
    @Test
    void aCompleteCopyOfTheDirectoryIsAccepted() throws IOException {
        StorageId id = binding(root).check();
        videos.add(newVideo());
        Files.copy(root.resolve(".storage-id"), otherRoot.resolve(".storage-id"), StandardCopyOption.COPY_ATTRIBUTES);

        assertThat(binding(otherRoot).check()).isEqualTo(id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not a uuid", "1-1-1-1-1", "0f8fad5b-d9cb-469f-a165-70867728950e and more"})
    void aDamagedIdentifierIsNotReplaced(String content) throws IOException {
        Files.writeString(root.resolve(".storage-id"), content);

        assertThatThrownBy(() -> binding(root).check())
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("VIDEO_STORAGE_DIR (app.video-storage.dir) has a file '.storage-id' that cannot be used.");

        assertThat(root.resolve(".storage-id")).hasContent(content);
    }

    @Test
    void aLinkIsNoIdentifier() throws IOException {
        StorageId id = new StorageIdFile(otherRoot).create();
        Files.createSymbolicLink(root.resolve(".storage-id"), otherRoot.resolve(".storage-id"));

        assertThatThrownBy(() -> binding(root).check()).isExactlyInstanceOf(IllegalStateException.class);

        assertThat(otherRoot.resolve(".storage-id")).hasContent(id.value().toString());
    }

    private StorageBinding binding(Path directory) {
        return new StorageBinding(directory, jdbc, transaction);
    }

    private UUID idInDatabase() {
        return jdbc.sql("select id from video_storage").query(UUID.class).single();
    }

    private static Video newVideo() {
        return Video.uploaded(VideoId.newId(), new VideoTitle("Lecture"), VideoFormat.MP4, 1, NOW);
    }

    private static List<Path> contentOf(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            return paths.filter(path -> !path.equals(directory)).sorted().toList();
        }
    }
}
