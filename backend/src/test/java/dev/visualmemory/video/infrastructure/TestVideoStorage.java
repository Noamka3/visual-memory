package dev.visualmemory.video.infrastructure;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** The real storage in a directory of a test, with an identifier and without a database. */
public final class TestVideoStorage {

    private TestVideoStorage() {
    }

    /** The directory keeps its identifier, so this can be called again for the same one. */
    public static LocalVideoFileStorage in(Path root) {
        return new LocalVideoFileStorage(root, idOf(StorageDirectories.prepareRoot(root)));
    }

    private static StorageId idOf(Path root) {
        StorageIdFile file = new StorageIdFile(root);
        try {
            return file.read().orElseGet(file::create);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /** For tests of the storage's configuration alone: the identifier usually comes from the database. */
    @TestConfiguration(proxyBeanMethods = false)
    static class IdentifierWithoutDatabase {

        @Bean
        StorageId storageId(VideoStorageLock lock) {
            return idOf(lock.root());
        }
    }
}
