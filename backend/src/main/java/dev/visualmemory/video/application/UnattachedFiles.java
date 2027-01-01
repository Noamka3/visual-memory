package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.StorageKey;
import java.util.List;

/**
 * Notes about files that may exist although no video refers to them (ARCHITECTURE §10.5).
 *
 * <p>A note is either about a running upload, or it says that the file is to be deleted. The second is
 * final: a note never goes back, and the upload it came from can no longer be completed.
 */
public interface UnattachedFiles {

    /** Before the file is written. */
    void addUpload(StorageKey key);

    /**
     * Part of the transaction that saves the video.
     *
     * @return false if there is no such note, because the upload was given up: then no video may be saved
     */
    boolean completeUpload(StorageKey key);

    /** The file is to be deleted. Without effect if the upload was completed, or was given up already. */
    void giveUpUpload(StorageKey key);

    /** Part of the transaction that deletes the video. */
    void addDeletion(StorageKey key);

    /** Whether it is saved for good that the file is to be deleted, and no video refers to it. */
    boolean isToBeDeleted(StorageKey key);

    /** After the file is gone. */
    void removeDeletion(StorageKey key);

    List<StorageKey> findAll();
}
