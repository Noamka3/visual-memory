package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.StorageKey;
import java.io.InputStream;
import org.springframework.core.io.Resource;

/**
 * Stores and serves video files by their server-generated {@link StorageKey}.
 *
 * <p>This port lives in the application layer, not in the domain: {@link #open} returns a
 * Spring {@link Resource}, which gives the file's length and opens its stream only when asked.
 * The content endpoint reads the requested bytes from that stream itself; it does not hand the
 * resource to Spring MVC (ARCHITECTURE §10.2 and §11.7). The domain stays free of Spring.
 *
 * <p>Failures:
 * <ul>
 *   <li>Input and storage failures throw a {@link VideoStorageException} (unchecked); invalid
 *       arguments throw {@link NullPointerException} or {@link IllegalArgumentException}.</li>
 *   <li>Exception messages name at most the storage key, but causes may contain absolute paths,
 *       and so may a returned resource's description or file. None of these is ever sent to a
 *       client: the API answers storage failures with fixed texts.</li>
 * </ul>
 */
public interface VideoFileStorage {

    /**
     * Streams {@code content} into a new file for {@code key} and returns the number of bytes stored.
     *
     * <ul>
     *   <li>The file appears under its key only when it is complete; no partial file is ever visible.</li>
     *   <li>An existing file is never overwritten: storing to a used key fails with
     *       {@link VideoFileExistsException}.</li>
     *   <li>At most {@code maxBytes + 1} bytes are read. More than {@code maxBytes} fails with
     *       {@link VideoFileTooLargeException}; empty content fails too.</li>
     *   <li>A failure while reading {@code content} throws {@link VideoUploadReadException}, so it
     *       can be told apart from a storage failure.</li>
     *   <li>The caller owns {@code content} and closes it.</li>
     * </ul>
     *
     * @param maxBytes the largest accepted size, at least 1
     */
    long store(StorageKey key, InputStream content, long maxBytes);

    /**
     * The stored file as a resource; fails if it is missing or is not a regular file. Nothing is
     * read here: the file is opened when the resource's stream is requested.
     */
    Resource open(StorageKey key);

    /**
     * Deletes whatever is stored under {@code key}, for good: when this returns, the file does not come
     * back after a power cut. Deleting a missing file does nothing, so a deletion can be repeated. A
     * symbolic link under the key is removed itself, never the file it points to.
     *
     * @throws VideoStorageException if the file, or the whole storage, cannot be reached
     */
    void delete(StorageKey key);
}
