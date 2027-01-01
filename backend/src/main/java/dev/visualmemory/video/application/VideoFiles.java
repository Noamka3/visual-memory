package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.StorageKey;
import java.io.InputStream;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stores and deletes the files of videos, and is the only class that does. Every file without a video is
 * noted in the database first, so that a crash at any moment leaves a note (ARCHITECTURE §10.5).
 *
 * <p>Two rules keep every saved video safe:
 * <ol>
 *   <li>A file is deleted only if the database says that it is to be deleted ({@link #removeFile}).</li>
 *   <li>A video is saved only together with the end of its upload's note ({@link #attach}). A note that
 *       says "to be deleted" has no such end.</li>
 * </ol>
 *
 * <p>No transaction and no connection is held while a file is written or deleted. If the outcome of a
 * commit is unknown, nothing is guessed: the note, or its absence, tells it at the next start.
 */
public class VideoFiles {

    private static final Logger log = LoggerFactory.getLogger(VideoFiles.class);

    private final VideoFileStorage storage;
    private final UnattachedFiles notes;

    public VideoFiles(VideoFileStorage storage, UnattachedFiles notes) {
        this.storage = Objects.requireNonNull(storage, "storage is required");
        this.notes = Objects.requireNonNull(notes, "notes are required");
    }

    /**
     * Writes the file of a new video. Afterwards either {@link #attach} or {@link #discard} has to follow.
     *
     * @return the number of bytes stored
     * @see VideoFileStorage#store
     */
    public long store(StorageKey key, InputStream content, long maxBytes) {
        notes.addUpload(key);
        try {
            return storage.store(key, content, maxBytes);
        } catch (VideoFileExistsException failure) {
            forgetUpload(key, failure);
            throw failure;
        } catch (RuntimeException | Error failure) {
            discard(key, failure);
            throw failure;
        }
    }

    /** The file now belongs to a video. Call it in the transaction that saves the video. */
    public void attach(StorageKey key) {
        if (!notes.completeUpload(key)) {
            throw new IllegalStateException("the upload was given up, so its video cannot be saved");
        }
    }

    /** Deletes the file of an upload that failed and of which nothing can be committed any more. */
    public void discard(StorageKey key, Throwable failure) {
        try {
            notes.giveUpUpload(key);
            removeFile(key);
        } catch (RuntimeException | Error deleteFailure) {
            failure.addSuppressed(deleteFailure);
            logNotDeletedYet(key, deleteFailure);
        }
    }

    /** The file no longer belongs to a video. Call it in the transaction that deletes the video. */
    public void release(StorageKey key) {
        notes.addDeletion(key);
    }

    /** Deletes a released file, after that transaction is committed. If this fails, the next start tries again. */
    public void delete(StorageKey key) {
        try {
            removeFile(key);
        } catch (RuntimeException failure) {
            logNotDeletedYet(key, failure);
        }
    }

    /**
     * Ends what an earlier run could not end. Only at the start, before the first request: then no upload is
     * running, so every note about one is about an upload that was interrupted.
     */
    public void finishInterruptedWork() {
        List<StorageKey> keys = notes.findAll();
        for (StorageKey key : keys) {
            if (hasGivenUpUpload(key)) {
                delete(key);
            }
        }
        if (!keys.isEmpty()) {
            log.info("Looked at {} file(s) of interrupted uploads and deletions", keys.size());
        }
    }

    /** False if PostgreSQL is still committing this upload after a crash, so nobody can tell its outcome. */
    private boolean hasGivenUpUpload(StorageKey key) {
        try {
            notes.giveUpUpload(key);
            return true;
        } catch (RuntimeException failure) {
            log.error("It is not known yet whether the file {} belongs to a video, so it stays. The next start looks"
                    + " again: {}", key, failure.getClass().getName());
            return false;
        }
    }

    /** The one place that deletes a file. Can be repeated after a crash at any step. */
    private void removeFile(StorageKey key) {
        // Asked again on purpose. The commit of an upload can succeed long after it seemed lost, and then
        // the note is gone and the file belongs to a video.
        if (notes.isToBeDeleted(key)) {
            storage.delete(key);
            notes.removeDeletion(key);
        }
    }

    /** The file under this key is not from this upload, so only the note goes. */
    private void forgetUpload(StorageKey key, Throwable failure) {
        try {
            notes.giveUpUpload(key);
            notes.removeDeletion(key);
        } catch (RuntimeException noteFailure) {
            failure.addSuppressed(noteFailure);
        }
    }

    private static void logNotDeletedYet(StorageKey key, Throwable failure) {
        log.error("The file {} could not be deleted yet, the next start tries again: {}",
                key, failure.getClass().getName());
    }
}
