package dev.visualmemory.video.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The lock inside one process. That it also stops another process, and is released when a process is
 * killed, is tested with the packaged backend (ai-service/tests/e2e/test_backend_leftovers_e2e.py).
 */
class VideoStorageLockTest {

    private static final String IN_USE =
            "VIDEO_STORAGE_DIR (app.video-storage.dir) is already used by another running backend.";

    @TempDir
    private Path root;

    @Test
    void createsTheDirectoryAndNamesItsRealPath() throws IOException {
        Path newRoot = root.resolve("fresh").resolve("nested");

        try (VideoStorageLock lock = VideoStorageLock.take(newRoot)) {
            assertThat(lock.root()).isEqualTo(newRoot.toRealPath());
        }
    }

    @Test
    void aSecondBackendIsRefusedUntilTheFirstHasEnded() {
        VideoStorageLock first = VideoStorageLock.take(root);

        assertThatThrownBy(() -> VideoStorageLock.take(root))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage(IN_USE);

        first.close();
        VideoStorageLock.take(root).close();
    }

    @Test
    void anotherNameOfTheSameDirectoryIsRefusedToo() throws IOException {
        Path storage = Files.createDirectory(root.resolve("storage"));
        Path link = Files.createSymbolicLink(root.resolve("link"), storage);

        try (VideoStorageLock lock = VideoStorageLock.take(storage)) {
            assertThatThrownBy(() -> VideoStorageLock.take(link)).hasMessage(IN_USE);
        }
    }

    @Test
    void anotherDirectoryCanBeUsedAtTheSameTime() {
        try (VideoStorageLock first = VideoStorageLock.take(root.resolve("first"));
                VideoStorageLock second = VideoStorageLock.take(root.resolve("second"))) {
            assertThat(first.root()).isNotEqualTo(second.root());
        }
    }

    @Test
    void aLinkInPlaceOfTheLockFileIsNotFollowed() throws IOException {
        Path elsewhere = root.resolve("elsewhere");
        Path storage = Files.createDirectory(root.resolve("storage"));
        Files.createSymbolicLink(storage.resolve(".lock"), elsewhere);

        assertThatThrownBy(() -> VideoStorageLock.take(storage)).isExactlyInstanceOf(IllegalStateException.class);
        assertThat(elsewhere).doesNotExist();
    }

    @Test
    void aDirectoryThatCannotBeUsedIsRefusedWithoutNamingIt() throws IOException {
        assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
        Path file = Files.writeString(root.resolve("not-a-directory"), "x");
        Path readOnly = Files.createDirectory(root.resolve("read-only"));
        Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertThat(List.of(messageOf(file), messageOf(readOnly))).containsExactly(
                    "VIDEO_STORAGE_DIR (app.video-storage.dir) must be a directory that can be created and read.",
                    "VIDEO_STORAGE_DIR (app.video-storage.dir) must be a writable directory that supports file locks.");
        } finally {
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /** Opening and closing the file a second time in this process would release the lock without a word. */
    @Test
    void noOtherClassKnowsTheLockFile() throws IOException {
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            List<String> classesWithTheName = sources.filter(path -> path.toString().endsWith(".java"))
                    .filter(VideoStorageLockTest::namesTheLockFile)
                    .map(path -> path.getFileName().toString())
                    .toList();

            assertThat(classesWithTheName).containsExactly("VideoStorageLock.java");
        }
    }

    private static boolean namesTheLockFile(Path source) {
        try {
            return Files.readString(source).contains("\".lock\"");
        } catch (IOException ex) {
            throw new AssertionError(ex);
        }
    }

    private static String messageOf(Path configuredRoot) {
        return catchThrowable(() -> VideoStorageLock.take(configuredRoot)).getMessage();
    }
}
