package dev.visualmemory.video.infrastructure;

import dev.visualmemory.video.application.VideoStorageException;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Prepares the directories of the video storage when the backend starts. Messages never name their paths. */
final class StorageDirectories {

    private static final Logger log = LoggerFactory.getLogger(StorageDirectories.class);
    private static final String SETTING = VideoStorageProperties.SETTING;

    private StorageDirectories() {
    }

    static Path prepareRoot(Path configuredRoot) {
        try {
            Path absolute = configuredRoot.toAbsolutePath().normalize();
            Files.createDirectories(absolute);
            return absolute.toRealPath();
        } catch (IOException ex) {
            throw new IllegalStateException(SETTING + " must be a directory that can be created and read.", ex);
        }
    }

    /** Creates the directory if it is missing, and refuses a file or a symbolic link in its place. */
    static Path realSubdirectory(Path root, String name) {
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

    /** @throws VideoStorageException if the disk cannot be asked, for example because it is gone */
    static long freeSpace(Path directory) {
        try {
            return Files.getFileStore(directory).getUsableSpace();
        } catch (IOException ex) {
            throw new VideoStorageException("could not read the free space of the video storage", ex);
        }
    }

    /** Asks the operating system to flush the names in this directory to the device. */
    static void force(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /**
     * Removes the files that a crash, a power cut or a failed removal left in a directory for temporary
     * files. Only names of the given form are touched. Call it while {@link VideoStorageLock} is held and
     * before the first request: then no file in the directory can be in use. A file that cannot be
     * removed takes up space but harms nothing, so it is only logged.
     */
    static void removeLeftovers(Path directory, Pattern temporaryName) {
        int removed = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                boolean isLeftover = temporaryName.matcher(entry.getFileName().toString()).matches();
                if (isLeftover && isRemoved(entry)) {
                    removed++;
                }
            }
        } catch (IOException | DirectoryIteratorException ex) {
            log.warn("Could not look for temporary files in {}: {}", directory.getFileName(), ex.getClass().getName());
        }
        if (removed > 0) {
            log.info("Removed {} temporary file(s) of an earlier run from {}", removed, directory.getFileName());
        }
    }

    private static boolean isRemoved(Path leftover) {
        try {
            Files.delete(leftover);
            return true;
        } catch (IOException ex) {
            log.warn("Could not remove the temporary file {}: {}", leftover.getFileName(), ex.getClass().getName());
            return false;
        }
    }
}
