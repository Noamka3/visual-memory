package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.InMemoryUnattachedFiles.State.TO_DELETE;
import static dev.visualmemory.video.application.InMemoryUnattachedFiles.State.UPLOADING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.Resource;

/**
 * The order in which {@link VideoFiles} changes the notes and the files, and what a crash between two of
 * these steps leaves. The real database and the real files are in the integration tests and in tests/e2e.
 */
@ExtendWith(OutputCaptureExtension.class)
class VideoFilesTest {

    private static final InputStream CONTENT = new ByteArrayInputStream(new byte[] {1});

    private final InMemoryUnattachedFiles notes = new InMemoryUnattachedFiles();
    private final StoredFiles storage = new StoredFiles();
    private final VideoFiles files = new VideoFiles(storage, notes);
    private final StorageKey key = newKey();

    @Test
    void theFileIsNotedBeforeItIsWritten() {
        storage.whenStoring = () -> assertThat(notes.notes).containsEntry(key, UPLOADING);

        files.store(key, CONTENT, 1);

        assertThat(storage.keys).containsExactly(key);
        assertThat(notes.notes).containsEntry(key, UPLOADING);
    }

    @Test
    void withoutANoteNoFileIsWritten() {
        notes.notes.put(key, TO_DELETE);

        assertThatThrownBy(() -> files.store(key, CONTENT, 1)).isInstanceOf(IllegalStateException.class);

        assertThat(storage.keys).isEmpty();
        assertThat(notes.notes).containsEntry(key, TO_DELETE);
    }

    @Test
    void anAttachedFileIsNoLongerNoted() {
        files.store(key, CONTENT, 1);

        files.attach(key);

        assertThat(notes.notes).isEmpty();
    }

    @Test
    void aFileWithoutANoteCannotBeAttached() {
        assertThatThrownBy(() -> files.attach(key)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFailedStoreLeavesNeitherFileNorNoteAndKeepsItsFailure() {
        VideoStorageException failure = new VideoStorageException("simulated");
        storage.whenStoring = () -> {
            throw failure;
        };

        assertThatThrownBy(() -> files.store(key, CONTENT, 1)).isSameAs(failure);

        assertThat(storage.keys).isEmpty();
        assertThat(notes.notes).isEmpty();
    }

    @Test
    void aFileOfSomebodyElseUnderTheKeyStays() {
        storage.keys.add(key);

        assertThatThrownBy(() -> files.store(key, CONTENT, 1)).isInstanceOf(VideoFileExistsException.class);

        assertThat(storage.keys).containsExactly(key);
        assertThat(notes.notes).isEmpty();
    }

    @Test
    void aDiscardedFileIsNotedAsToBeDeletedBeforeItIsDeleted() {
        files.store(key, CONTENT, 1);
        storage.whenDeleting = () -> assertThat(notes.notes).containsEntry(key, TO_DELETE);

        files.discard(key, new RuntimeException());

        assertThat(storage.keys).isEmpty();
        assertThat(notes.notes).isEmpty();
    }

    /** The commit had succeeded after all: the note is gone, so the file belongs to a video. */
    @Test
    void discardingAnAttachedFileKeepsIt() {
        files.store(key, CONTENT, 1);
        files.attach(key);

        files.discard(key, new RuntimeException());

        assertThat(storage.keys).containsExactly(key);
    }

    @Test
    void deletingAFileThatWasNotReleasedKeepsIt() {
        storage.keys.add(key);

        files.delete(key);

        assertThat(storage.keys).containsExactly(key);
    }

    @Test
    void aReleasedFileThatCannotBeDeletedKeepsItsNote(CapturedOutput output) {
        storage.keys.add(key);
        files.release(key);
        storage.whenDeleting = () -> {
            throw new VideoStorageException("MARKER");
        };

        files.delete(key);

        assertThat(notes.notes).containsEntry(key, TO_DELETE);
        assertThat(LogEvents.of(output).from(VideoFiles.class)).singleElement().satisfies(event ->
                assertThat(event.message()).isEqualTo("The file " + key + " could not be deleted yet, the next start"
                        + " tries again: " + VideoStorageException.class.getName()));
        assertThat(output).doesNotContain("MARKER");
    }

    @Test
    void theStartEndsInterruptedUploadsAndDeletionsAndTouchesNothingElse() {
        StorageKey ofAVideo = newKey();
        StorageKey ofAnUpload = newKey();
        StorageKey ofADeletedVideo = newKey();
        StorageKey alreadyDeleted = newKey();
        storage.keys.addAll(List.of(ofAVideo, ofAnUpload, ofADeletedVideo));
        notes.notes.put(ofAnUpload, UPLOADING);
        notes.notes.put(ofADeletedVideo, TO_DELETE);
        notes.notes.put(alreadyDeleted, TO_DELETE);

        files.finishInterruptedWork();

        assertThat(storage.keys).containsExactly(ofAVideo);
        assertThat(notes.notes).isEmpty();
    }

    @Test
    void aFileThatCannotBeDeletedDoesNotStopTheOthers() {
        StorageKey other = newKey();
        storage.keys.addAll(List.of(key, other));
        notes.notes.put(key, TO_DELETE);
        notes.notes.put(other, TO_DELETE);
        storage.undeletable = key;

        files.finishInterruptedWork();

        assertThat(storage.keys).containsExactly(key);
        assertThat(notes.notes).containsOnlyKeys(key);
    }

    /** Nobody can tell the outcome of its commit yet, so the file and the note stay. */
    @Test
    void anUploadThatCannotBeGivenUpYetKeepsItsFile(CapturedOutput output) {
        storage.keys.add(key);
        InMemoryUnattachedFiles lockedNotes = new InMemoryUnattachedFiles() {
            @Override
            public void giveUpUpload(StorageKey ignored) {
                throw new IllegalStateException("MARKER");
            }
        };
        lockedNotes.addUpload(key);

        new VideoFiles(storage, lockedNotes).finishInterruptedWork();

        assertThat(storage.keys).containsExactly(key);
        assertThat(lockedNotes.notes).containsEntry(key, UPLOADING);
        assertThat(output).contains("It is not known yet whether the file " + key + " belongs to a video")
                .doesNotContain("MARKER");
    }

    /** A crash after every single step of the recovery, and then a start without one. */
    @Test
    void aCrashDuringTheRecoveryIsRepairedByTheNextStart() {
        for (int stepsBeforeTheCrash = 0; stepsBeforeTheCrash < 5; stepsBeforeTheCrash++) {
            InMemoryUnattachedFiles crashingNotes = new InMemoryUnattachedFiles();
            StoredFiles survivingStorage = new StoredFiles();
            StorageKey ofAVideo = newKey();
            StorageKey ofAnUpload = newKey();
            survivingStorage.keys.addAll(List.of(ofAVideo, ofAnUpload));
            crashingNotes.notes.put(ofAnUpload, UPLOADING);
            Steps steps = new Steps(stepsBeforeTheCrash);
            VideoFiles crashing = new VideoFiles(steps.watch(survivingStorage), steps.watch(crashingNotes));

            assertThatThrownBy(crashing::finishInterruptedWork).isInstanceOf(Crash.class);
            assertThat(survivingStorage.keys).contains(ofAVideo);
            survivingStorage.whenDeleting = () -> { };
            new VideoFiles(survivingStorage, crashingNotes).finishInterruptedWork();

            assertThat(survivingStorage.keys).as("after %d steps", stepsBeforeTheCrash).containsExactly(ofAVideo);
            assertThat(crashingNotes.notes).as("after %d steps", stepsBeforeTheCrash).isEmpty();
        }
    }

    private static StorageKey newKey() {
        return StorageKey.forVideo(VideoId.newId(), VideoFormat.MP4);
    }

    /** Which files exist, without a disk. */
    private static final class StoredFiles implements VideoFileStorage {

        final Set<StorageKey> keys = new HashSet<>();
        Runnable whenStoring = () -> { };
        Runnable whenDeleting = () -> { };
        StorageKey undeletable;

        @Override
        public long store(StorageKey key, InputStream content, long maxBytes) {
            whenStoring.run();
            if (!keys.add(key)) {
                throw new VideoFileExistsException("taken", null);
            }
            return 1;
        }

        @Override
        public Resource open(StorageKey key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(StorageKey key) {
            whenDeleting.run();
            if (key.equals(undeletable)) {
                throw new VideoStorageException("simulated");
            }
            keys.remove(key);
        }
    }

    /** Not an exception that the code may handle: the process is gone. */
    private static final class Crash extends Error {
    }

    /** Lets a number of steps happen, and stops at the next one before it does anything. */
    private static final class Steps {

        private int left;

        Steps(int left) {
            this.left = left;
        }

        void next() {
            if (left == 0) {
                throw new Crash();
            }
            left--;
        }

        VideoFileStorage watch(StoredFiles storage) {
            storage.whenDeleting = this::next;
            return storage;
        }

        UnattachedFiles watch(UnattachedFiles notes) {
            return (UnattachedFiles) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {UnattachedFiles.class}, (proxy, method, arguments) -> {
                        next();
                        return method.invoke(notes, arguments);
                    });
        }
    }
}
