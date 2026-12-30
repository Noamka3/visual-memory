package dev.visualmemory.video.infrastructure;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import dev.visualmemory.video.application.VideoFileStorage;
import dev.visualmemory.video.application.VideoFileTooLargeException;
import dev.visualmemory.video.application.VideoStorageException;
import dev.visualmemory.video.application.VideoUploadReadException;
import dev.visualmemory.video.domain.StorageKey;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;

/**
 * Stores video files in a local directory.
 *
 * <p>Layout under the storage root:
 * <ul>
 *   <li>{@code videos/<uuid>.<ext>}: complete files only, one per storage key.</li>
 *   <li>{@code .incoming/<random uuid>.part}: files while they are being written.</li>
 * </ul>
 *
 * <p>How a file is stored:
 * <ol>
 *   <li>The content is streamed through a fixed 64 KiB buffer into a new temporary file
 *       ({@code CREATE_NEW}, which never follows a symbolic link).</li>
 *   <li>The operating system is asked to flush the data to the device ({@code FileChannel.force},
 *       an fsync). A disk that acknowledges writes it has only cached is not covered.</li>
 *   <li>The file is published with a hard link to its final name. Creating a link is atomic and
 *       fails if the name is taken, so an existing file is never overwritten. {@code ATOMIC_MOVE}
 *       is not used: on Linux and macOS it silently replaces an existing target.</li>
 *   <li>The operating system is asked to flush the directory as well: the new name is part of it, and
 *       not of the file. Without this, a power cut could leave a video in the database whose file is
 *       gone.</li>
 *   <li>The temporary name is removed. On failure, only files that this call created are removed.</li>
 * </ol>
 *
 * <p>Startup fails unless {@code videos/} and {@code .incoming/} are real directories (not
 * symbolic links), a hard link from {@code .incoming/} into {@code videos/} works, and directories can
 * be flushed. The root itself may be a symbolic link: the operator chooses it.
 *
 * <p>Limits (threat model: bugs and malformed keys, not a local attacker who can write to the
 * storage directory):
 * <ul>
 *   <li>{@link #open} checks the file and then returns a resource that opens it later. A process
 *       that can write to the directory could swap the file in between.</li>
 *   <li>If the root itself had to be created, its own name in the directory above is not flushed.</li>
 *   <li>{@link #delete} does not flush the directory. After a power cut, a deleted file can be there
 *       again, without a video.</li>
 *   <li>A file can be left in {@code .incoming/}: if the process is killed while writing, or if
 *       removing the temporary name fails. If that happens after the link was created, the leftover
 *       is a second name of the stored file, so {@link #delete} does not free its disk space until
 *       the leftover is removed. Leftovers are not cleaned up automatically yet.</li>
 * </ul>
 */
public final class LocalVideoFileStorage implements VideoFileStorage {

    static final String VIDEOS_DIRECTORY = "videos";
    static final String INCOMING_DIRECTORY = ".incoming";
    static final String TEMPORARY_SUFFIX = ".part";

    private static final Logger log = LoggerFactory.getLogger(LocalVideoFileStorage.class);
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final String SETTING = VideoStorageProperties.SETTING;

    private final Path videos;
    private final Path incoming;

    /** Prepares and checks the directory; fails fast with an {@link IllegalStateException}. */
    public LocalVideoFileStorage(Path configuredRoot) {
        Objects.requireNonNull(configuredRoot, "storage root is required");
        Path root = prepareRoot(configuredRoot);
        this.videos = realSubdirectory(root, VIDEOS_DIRECTORY);
        this.incoming = realSubdirectory(root, INCOMING_DIRECTORY);
        verifyHardLinks();
        verifyDirectoriesCanBeForced(root);
        log.info("Video storage directory: {}", root);
    }

    @Override
    public long store(StorageKey key, InputStream content, long maxBytes) {
        Objects.requireNonNull(key, "storage key is required");
        Objects.requireNonNull(content, "content is required");
        if (maxBytes < 1) {
            throw new IllegalArgumentException("max bytes must be at least 1");
        }
        Path target = resolve(key);
        Path temporary = incoming.resolve(UUID.randomUUID() + TEMPORARY_SUFFIX);
        FileChannel channel = createTemporary(temporary, key);
        try {
            long size = writeAndForce(channel, content, maxBytes, key);
            publish(temporary, target, key);
            makeNameDurable(target, temporary, key);
            removeTemporaryAfterPublish(temporary, key);
            return size;
        } catch (RuntimeException | Error failure) {
            discardTemporary(temporary, failure);
            throw failure;
        }
    }

    @Override
    public Resource open(StorageKey key) {
        Path path = resolve(Objects.requireNonNull(key, "storage key is required"));
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException ex) {
            throw new VideoStorageException("no stored file for storage key " + key, ex);
        } catch (IOException ex) {
            throw new VideoStorageException("could not read the stored file for storage key " + key, ex);
        }
        if (!attributes.isRegularFile()) {
            throw new VideoStorageException("the stored file for storage key " + key + " is not a regular file");
        }
        return new FileSystemResource(path);
    }

    @Override
    public void delete(StorageKey key) {
        Path path = resolve(Objects.requireNonNull(key, "storage key is required"));
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            throw new VideoStorageException("could not delete the stored file for storage key " + key, ex);
        }
    }

    /**
     * Resolves {@code relativePath} inside {@code directory} and rejects any result outside it.
     * {@link StorageKey} already allows no traversal; this is a second line of defense.
     */
    static Path resolveInside(Path directory, String relativePath) {
        Path resolved = directory.resolve(relativePath).normalize();
        if (!resolved.startsWith(directory) || resolved.equals(directory)) {
            throw new VideoStorageException("storage key resolves outside the storage directory");
        }
        return resolved;
    }

    private Path resolve(StorageKey key) {
        String fileName = key.value().substring(VIDEOS_DIRECTORY.length() + 1);
        return resolveInside(videos, fileName);
    }

    private static FileChannel createTemporary(Path temporary, StorageKey key) {
        try {
            return FileChannel.open(temporary, CREATE_NEW, WRITE);
        } catch (IOException ex) {
            throw new VideoStorageException("could not create a temporary file for storage key " + key, ex);
        }
    }

    private static long writeAndForce(FileChannel channel, InputStream content, long maxBytes, StorageKey key) {
        try (channel) {
            long size = copy(content, channel, maxBytes, key);
            if (size == 0) {
                throw new VideoStorageException("video content is empty");
            }
            channel.force(true);
            return size;
        } catch (IOException ex) {
            throw new VideoStorageException("could not write the video file for storage key " + key, ex);
        }
    }

    /**
     * Copies at most {@code maxBytes + 1} bytes. While fewer than {@value #BUFFER_BYTES} bytes are
     * still allowed, it asks for exactly one byte more than allowed, so going over the limit is
     * detected without reading further. No sum can overflow: {@code written <= maxBytes} holds.
     */
    private static long copy(InputStream content, FileChannel channel, long maxBytes, StorageKey key)
            throws IOException {
        byte[] bytes = new byte[BUFFER_BYTES];
        long written = 0;
        while (true) {
            long allowed = maxBytes - written;
            int request = allowed < BUFFER_BYTES ? (int) allowed + 1 : BUFFER_BYTES;
            int read = readContent(content, bytes, request, key);
            if (read < 0) {
                return written;
            }
            if (read > allowed) {
                throw new VideoFileTooLargeException(maxBytes);
            }
            writeFully(channel, ByteBuffer.wrap(bytes, 0, read));
            written += read;
        }
    }

    private static int readContent(InputStream content, byte[] bytes, int request, StorageKey key) {
        try {
            return content.read(bytes, 0, request);
        } catch (IOException ex) {
            throw new VideoUploadReadException("could not read the video content for storage key " + key, ex);
        }
    }

    /** A channel may write fewer bytes than asked; keep writing until the buffer is empty. */
    private static void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static void publish(Path temporary, Path target, StorageKey key) {
        try {
            Files.createLink(target, temporary);
        } catch (FileAlreadyExistsException ex) {
            throw new VideoStorageException("a file already exists for storage key " + key, ex);
        } catch (IOException ex) {
            throw new VideoStorageException("could not publish the video file for storage key " + key, ex);
        }
    }

    /** If this fails, the caller is told that nothing was stored, so the published file is removed again. */
    private void makeNameDurable(Path target, Path temporary, StorageKey key) {
        try {
            forceDirectory(videos);
        } catch (IOException ex) {
            VideoStorageException failure =
                    new VideoStorageException("could not make the video file durable for storage key " + key, ex);
            discardPublished(target, temporary, key, failure);
            throw failure;
        }
    }

    /** Asks the operating system to flush the names in this directory to the device. */
    private static void forceDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, READ)) {
            channel.force(true);
        }
    }

    /**
     * The file is already stored under its key, so a failure here is only logged. The leftover is a
     * second hard link: it keeps the data on disk even after {@link #delete}. The log names the
     * leftover file, which is a random name chosen here, and never its directory.
     */
    private static void removeTemporaryAfterPublish(Path temporary, StorageKey key) {
        try {
            Files.delete(temporary);
        } catch (IOException ex) {
            log.warn("Stored storage key {} but could not remove its temporary file {}: {}",
                    key, temporary.getFileName(), ex.getClass().getName());
        }
    }

    /**
     * Removes {@code target} only if it is the file that this call published: then it is the same file
     * as {@code temporary}, under a second name.
     */
    static void discardPublished(Path target, Path temporary, StorageKey key, Throwable failure) {
        try {
            if (Files.isSameFile(target, temporary)) {
                Files.delete(target);
            }
        } catch (IOException ex) {
            failure.addSuppressed(ex);
            log.error("Could not remove the file of the failed storage key {}: {}", key, ex.getClass().getName());
        }
    }

    private static void discardTemporary(Path temporary, Throwable failure) {
        try {
            Files.deleteIfExists(temporary);
        } catch (IOException ex) {
            failure.addSuppressed(ex);
        }
    }

    private static Path prepareRoot(Path configuredRoot) {
        try {
            Path absolute = configuredRoot.toAbsolutePath().normalize();
            Files.createDirectories(absolute);
            return absolute.toRealPath();
        } catch (IOException ex) {
            throw new IllegalStateException(SETTING + " must be a directory that can be created and read.", ex);
        }
    }

    private static Path realSubdirectory(Path root, String name) {
        Path directory = root.resolve(name);
        try {
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException ex) {
            // Already present; checked below.
        } catch (IOException ex) {
            throw new IllegalStateException(SETTING + " must be a writable directory.", ex);
        }
        try {
            if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory()) {
                throw new IllegalStateException(
                        SETTING + " must contain '" + name + "' as a directory, not a file or a symbolic link.");
            }
        } catch (IOException ex) {
            throw new IllegalStateException(SETTING + " must be a readable directory.", ex);
        }
        return directory;
    }

    /** Links a probe file from {@code .incoming/} into {@code videos/}, exactly as {@link #store} does. */
    private void verifyHardLinks() {
        String probe = UUID.randomUUID().toString();
        Path source = incoming.resolve(probe + TEMPORARY_SUFFIX);
        Path link = videos.resolve("." + probe + ".probe");
        boolean sourceCreated = false;
        boolean linkCreated = false;
        try {
            Files.createFile(source);
            sourceCreated = true;
            Files.createLink(link, source);
            linkCreated = true;
        } catch (IOException | UnsupportedOperationException ex) {
            throw new IllegalStateException(
                    SETTING + " must be writable and support hard links between its subdirectories.", ex);
        } finally {
            removeProbe(link, linkCreated);
            removeProbe(source, sourceCreated);
        }
    }

    /** Also makes the two directories themselves durable, which may have just been created. */
    private void verifyDirectoriesCanBeForced(Path root) {
        try {
            forceDirectory(root);
            forceDirectory(videos);
        } catch (IOException ex) {
            throw new IllegalStateException(
                    SETTING + " must support synchronizing its directories with the disk.", ex);
        }
    }

    private static void removeProbe(Path probe, boolean created) {
        if (!created) {
            return;
        }
        try {
            Files.delete(probe);
        } catch (IOException ex) {
            log.warn("Could not remove a startup probe file from the video storage directory: {}",
                    ex.getClass().getName());
        }
    }
}
