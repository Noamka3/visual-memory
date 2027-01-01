package dev.visualmemory.video.infrastructure;

import static dev.visualmemory.video.infrastructure.LocalVideoFileStorage.INCOMING_DIRECTORY;
import static dev.visualmemory.video.infrastructure.LocalVideoFileStorage.VIDEOS_DIRECTORY;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.Mockito.mockStatic;

import dev.visualmemory.support.LogEvents;
import dev.visualmemory.video.application.VideoFileExistsException;
import dev.visualmemory.video.application.VideoFileTooLargeException;
import dev.visualmemory.video.application.VideoStorageException;
import dev.visualmemory.video.application.VideoUploadReadException;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Comparator;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.Resource;

/**
 * File-level tests of the local storage. The time limit turns a hang (for example, a broken size
 * check that loops forever) into a failure; a separate thread is needed because a busy loop
 * ignores interruption.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@ExtendWith(OutputCaptureExtension.class)
class LocalVideoFileStorageTest {

    private static final long NO_LIMIT = Long.MAX_VALUE;
    private static final long TIMEOUT_SECONDS = 10;
    private static final StorageId ANY_ID = new StorageId(UUID.randomUUID());

    @TempDir
    private Path root;

    private LocalVideoFileStorage storage;
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        storage = TestVideoStorage.in(root);
        executor = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @Nested
    class Store {

        @Test
        void storesTheContentUnderItsKeyAndLeavesNoTemporaryFile() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            byte[] content = "video bytes".getBytes(UTF_8);

            long size = storage.store(key, new ByteArrayInputStream(content), NO_LIMIT);

            assertThat(size).isEqualTo(content.length);
            assertThat(Files.readAllBytes(pathOf(key))).isEqualTo(content);
            assertThat(incomingFiles()).isEmpty();
        }

        @Test
        void streamsContentLargerThanTheBufferWithoutChangingIt() throws IOException {
            StorageKey key = newKey(VideoFormat.WEBM);
            long length = 20L * 1024 * 1024 + 7; // many buffers plus a partial one

            long size = storage.store(key, new PatternStream(length), NO_LIMIT);

            assertThat(size).isEqualTo(length);
            assertThat(Files.size(pathOf(key))).isEqualTo(length);
            assertThat(crc(Files.newInputStream(pathOf(key)))).isEqualTo(crc(new PatternStream(length)));
        }

        @Test
        void acceptsContentOfExactlyTheMaximumSize() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);

            assertThat(storage.store(key, new PatternStream(100), 100)).isEqualTo(100);
            assertThat(Files.size(pathOf(key))).isEqualTo(100);
        }

        @ParameterizedTest
        @ValueSource(longs = {1, 100, 64 * 1024 - 1, 64 * 1024, 64 * 1024 + 1, 3 * 64 * 1024})
        void rejectsContentOverTheMaximumAndReadsAtMostOneByteMore(long maxBytes) throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            PatternStream content = new PatternStream(maxBytes + 1_000_000);

            assertThatThrownBy(() -> storage.store(key, content, maxBytes))
                    .isInstanceOf(VideoFileTooLargeException.class)
                    .hasMessage("video file is larger than " + maxBytes + " bytes");

            assertThat(content.bytesRead()).isEqualTo(maxBytes + 1);
            assertThat(pathOf(key)).doesNotExist();
            assertThat(incomingFiles()).isEmpty();
        }

        @Test
        void aMaximumOfLongMaxValueDoesNotOverflow() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);

            assertThat(storage.store(key, new PatternStream(10), Long.MAX_VALUE)).isEqualTo(10);
            assertThat(Files.size(pathOf(key))).isEqualTo(10);
        }

        @Test
        void rejectsEmptyContentAndLeavesNoFile() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);

            assertThatThrownBy(() -> storage.store(key, InputStream.nullInputStream(), NO_LIMIT))
                    .isExactlyInstanceOf(VideoStorageException.class)
                    .hasMessage("video content is empty");

            assertThat(pathOf(key)).doesNotExist();
            assertThat(incomingFiles()).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(longs = {Long.MIN_VALUE, -1, 0})
        void rejectsAMaximumBelowOne(long maxBytes) {
            assertThatThrownBy(() -> storage.store(newKey(VideoFormat.MP4), new PatternStream(1), maxBytes))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("max bytes must be at least 1");
        }

        @Test
        void aFailingStreamLeavesNoFileAndKeepsTheCause() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            IOException broken = new IOException("connection reset");
            InputStream content = new FailingStream(200_000, broken);

            assertThatThrownBy(() -> storage.store(key, content, NO_LIMIT))
                    .isExactlyInstanceOf(VideoUploadReadException.class)
                    .hasMessage("could not read the video content for storage key " + key)
                    .hasCause(broken);

            assertThat(pathOf(key)).doesNotExist();
            assertThat(incomingFiles()).isEmpty();
        }

        @Test
        void aFailedStoreRemovesOnlyItsOwnTemporaryFile() throws IOException {
            Path foreign = Files.writeString(root.resolve(INCOMING_DIRECTORY).resolve("other-upload.part"), "keep");
            StorageKey used = newKey(VideoFormat.MP4);
            storage.store(used, new PatternStream(3), NO_LIMIT);

            assertThatThrownBy(() -> storage.store(newKey(VideoFormat.MP4), new PatternStream(50), 10))
                    .isInstanceOf(VideoFileTooLargeException.class);
            assertThatThrownBy(() -> storage.store(newKey(VideoFormat.MP4), new FailingStream(5, new IOException()), NO_LIMIT))
                    .isInstanceOf(VideoUploadReadException.class);
            assertThatThrownBy(() -> storage.store(used, new PatternStream(3), NO_LIMIT))
                    .hasMessageStartingWith("a file already exists");

            assertThat(incomingFiles()).containsExactly(foreign);
            assertThat(Files.readString(foreign)).isEqualTo("keep");
        }

        @Test
        void aFailedLinkLeavesNoFileAndReportsAPublishFailure() throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path videos = root.resolve(VIDEOS_DIRECTORY);
            StorageKey key = newKey(VideoFormat.MP4);
            Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                assertThatThrownBy(() -> storage.store(key, new PatternStream(10), NO_LIMIT))
                        .isExactlyInstanceOf(VideoStorageException.class)
                        .hasMessage("could not publish the video file for storage key " + key)
                        .hasCauseInstanceOf(IOException.class);
            } finally {
                Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            assertThat(pathOf(key)).doesNotExist();
            assertThat(incomingFiles()).isEmpty();
        }

        /**
         * With write but no read permission, a link can be created in the directory, but the directory
         * cannot be opened to synchronize it.
         */
        @Test
        void aNameThatCannotBeMadeDurableIsRemovedAgainAndOtherFilesStay() throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path videos = root.resolve(VIDEOS_DIRECTORY);
            StorageKey stored = newKey(VideoFormat.MP4);
            storage.store(stored, new PatternStream(3), NO_LIMIT);
            StorageKey key = newKey(VideoFormat.MP4);
            Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("-wx------"));
            try {
                assertThatThrownBy(() -> storage.store(key, new PatternStream(10), NO_LIMIT))
                        .isExactlyInstanceOf(VideoStorageException.class)
                        .hasMessage("could not make the video file durable for storage key " + key)
                        .hasCauseInstanceOf(IOException.class)
                        .hasNoSuppressedExceptions();
            } finally {
                Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            assertThat(pathOf(key)).doesNotExist();
            assertThat(pathOf(stored)).hasSize(3);
            assertThat(incomingFiles()).isEmpty();
        }

        @Test
        void afterAFailureItsOwnPublishedFileIsRemoved() throws IOException {
            Path temporary = Files.writeString(root.resolve(INCOMING_DIRECTORY).resolve("own.part"), "own");
            StorageKey key = newKey(VideoFormat.MP4);
            Path published = Files.createLink(pathOf(key), temporary);

            LocalVideoFileStorage.discardPublished(published, temporary, key, new VideoStorageException("failed"));

            assertThat(published).doesNotExist();
        }

        /** The same content is not enough: it has to be the same file. */
        @Test
        void afterAFailureAFileOfAnotherOperationUnderTheSameNameStays() throws IOException {
            Path temporary = Files.writeString(root.resolve(INCOMING_DIRECTORY).resolve("own.part"), "same");
            StorageKey key = newKey(VideoFormat.MP4);
            Path published = Files.writeString(pathOf(key), "same");

            LocalVideoFileStorage.discardPublished(published, temporary, key, new VideoStorageException("failed"));

            assertThat(published).hasContent("same");
        }

        @Test
        void aPublishedFileThatCannotBeRemovedIsLoggedByKeyWithoutItsPath(CapturedOutput output) throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path videos = root.resolve(VIDEOS_DIRECTORY);
            Path temporary = Files.writeString(root.resolve(INCOMING_DIRECTORY).resolve("own.part"), "own");
            StorageKey key = newKey(VideoFormat.MP4);
            Path published = Files.createLink(pathOf(key), temporary);
            VideoStorageException failure = new VideoStorageException("failed");
            Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                LocalVideoFileStorage.discardPublished(published, temporary, key, failure);
            } finally {
                Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("rwxr-xr-x"));
            }

            assertThat(failure.getSuppressed()).singleElement().isInstanceOf(IOException.class);
            LogEvents logs = LogEvents.of(output);
            assertThat(logs.messages()).contains("Could not remove the file of the failed storage key " + key
                    + ": java.nio.file.AccessDeniedException");
            assertThat(logs.text()).doesNotContain(published.toString());
        }

        /**
         * The directory of temporary files turns read-only once the content has been read. The
         * temporary file exists and the link under the key still works; only removing the
         * temporary file fails.
         */
        @Test
        void aTemporaryFileThatCannotBeRemovedIsLoggedByNameWithoutItsPath(CapturedOutput output) throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path incoming = root.resolve(INCOMING_DIRECTORY);
            StorageKey key = newKey(VideoFormat.MP4);
            byte[] bytes = "stored although its temporary file stays".getBytes(UTF_8);
            InputStream content = new FilterInputStream(new ByteArrayInputStream(bytes)) {
                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    int read = super.read(buffer, offset, length);
                    if (read < 0) {
                        Files.setPosixFilePermissions(incoming, PosixFilePermissions.fromString("r-xr-xr-x"));
                    }
                    return read;
                }
            };

            long stored;
            try {
                stored = storage.store(key, content, NO_LIMIT);
            } finally {
                Files.setPosixFilePermissions(incoming, PosixFilePermissions.fromString("rwxr-xr-x"));
            }

            assertThat(stored).isEqualTo(bytes.length);
            assertThat(pathOf(key)).hasBinaryContent(bytes);
            List<Path> leftovers = incomingFiles();
            assertThat(leftovers).hasSize(1);
            // An exception logged with its message, or a stack trace, would name the directory.
            LogEvents logs = LogEvents.of(output);
            assertThat(logs.messages())
                    .contains("could not remove its temporary file " + leftovers.getFirst().getFileName()
                            + ": java.nio.file.AccessDeniedException");
            assertThat(logs.text()).doesNotContain(INCOMING_DIRECTORY);
        }

        /** The directory of temporary files turns read-only just before reading the content fails. */
        @Test
        void aTemporaryFileThatCannotBeDiscardedIsKeptAsASuppressedFailure() throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path incoming = root.resolve(INCOMING_DIRECTORY);
            StorageKey key = newKey(VideoFormat.MP4);
            IOException broken = new IOException("connection reset");
            InputStream content = new InputStream() {
                @Override
                public int read() throws IOException {
                    Files.setPosixFilePermissions(incoming, PosixFilePermissions.fromString("r-xr-xr-x"));
                    throw broken;
                }
            };

            Throwable failure;
            try {
                failure = catchThrowable(() -> storage.store(key, content, NO_LIMIT));
            } finally {
                Files.setPosixFilePermissions(incoming, PosixFilePermissions.fromString("rwxr-xr-x"));
            }

            assertThat(failure).isExactlyInstanceOf(VideoUploadReadException.class).hasCause(broken);
            assertThat(failure.getSuppressed()).singleElement().isInstanceOf(IOException.class);
            assertThat(incomingFiles()).hasSize(1);
        }

        @Test
        void doesNotCloseTheCallersStream() throws IOException {
            CloseTrackingStream content = new CloseTrackingStream("abc".getBytes(UTF_8));

            storage.store(newKey(VideoFormat.MP4), content, NO_LIMIT);

            assertThat(content.closed).isFalse();
        }

        @Test
        void noFileAppearsUnderTheKeyWhileTheContentIsStillBeingWritten() throws Exception {
            StorageKey key = newKey(VideoFormat.MP4);
            byte[] firstPart = new byte[1000];
            PausingStream content = new PausingStream(firstPart, "rest".getBytes(UTF_8));

            Future<Long> stored = executor.submit(() -> storage.store(key, content, NO_LIMIT));
            content.awaitPaused();

            assertThat(pathOf(key)).doesNotExist();
            assertThat(incomingFiles()).singleElement()
                    .satisfies(part -> assertThat(Files.size(part)).isEqualTo(firstPart.length));

            content.resume();
            assertThat(stored.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isEqualTo(firstPart.length + 4L);
            assertThat(pathOf(key)).exists();
            assertThat(incomingFiles()).isEmpty();
        }
    }

    @Nested
    class NoOverwrite {

        @Test
        void storingToAUsedKeyFailsAndKeepsTheOriginalFile() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new ByteArrayInputStream("original".getBytes(UTF_8)), NO_LIMIT);

            assertThatThrownBy(() -> storage.store(key, new ByteArrayInputStream("other".getBytes(UTF_8)), NO_LIMIT))
                    .isExactlyInstanceOf(VideoFileExistsException.class)
                    .hasMessage("a file already exists for storage key " + key);

            assertThat(Files.readString(pathOf(key))).isEqualTo("original");
            assertThat(incomingFiles()).isEmpty();
        }

        @Test
        void ofTwoConcurrentWritesToOneKeyExactlyOneSucceeds() throws Exception {
            StorageKey key = newKey(VideoFormat.MP4);
            PausingStream first = new PausingStream("first-".getBytes(UTF_8), "a".getBytes(UTF_8));
            PausingStream second = new PausingStream("second".getBytes(UTF_8), "b".getBytes(UTF_8));
            Future<Long> one = executor.submit(() -> storage.store(key, first, NO_LIMIT));
            Future<Long> two = executor.submit(() -> storage.store(key, second, NO_LIMIT));
            first.awaitPaused();
            second.awaitPaused(); // both writes are in progress at the same time

            first.resume();
            second.resume();
            List<Boolean> succeeded = Stream.of(one, two).map(LocalVideoFileStorageTest::succeeded).toList();

            assertThat(succeeded).containsExactlyInAnyOrder(true, false);
            assertThat(Files.readString(pathOf(key))).isIn("first-a", "secondb");
            assertThat(incomingFiles()).isEmpty();
        }
    }

    @Nested
    class SymbolicLinks {

        @TempDir
        private Path outside;

        @Test
        void storeDoesNotWriteThroughALinkPlantedUnderTheKey() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            Path secret = Files.writeString(outside.resolve("secret.txt"), "untouched");
            Files.createSymbolicLink(pathOf(key), secret);

            assertThatThrownBy(() -> storage.store(key, new PatternStream(10), NO_LIMIT))
                    .isExactlyInstanceOf(VideoFileExistsException.class)
                    .hasMessage("a file already exists for storage key " + key);

            assertThat(Files.readString(secret)).isEqualTo("untouched");
            assertThat(incomingFiles()).isEmpty();
        }

        @Test
        void openRejectsALinkUnderTheKey() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            Files.createSymbolicLink(pathOf(key), Files.writeString(outside.resolve("secret.txt"), "secret"));

            assertThatThrownBy(() -> storage.open(key))
                    .isExactlyInstanceOf(VideoStorageException.class)
                    .hasMessage("the stored file for storage key " + key + " is not a regular file");
        }

        @Test
        void deleteRemovesOnlyTheLinkNotItsTarget() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            Path secret = Files.writeString(outside.resolve("secret.txt"), "untouched");
            Files.createSymbolicLink(pathOf(key), secret);

            storage.delete(key);

            assertThat(pathOf(key)).doesNotExist();
            assertThat(Files.readString(secret)).isEqualTo("untouched");
        }

        @Test
        void startupRejectsAVideosDirectoryThatIsALink() throws IOException {
            Path newRoot = Files.createDirectory(outside.resolve("root"));
            Files.createSymbolicLink(newRoot.resolve(VIDEOS_DIRECTORY), Files.createDirectory(outside.resolve("elsewhere")));

            assertThatThrownBy(() -> new LocalVideoFileStorage(newRoot, ANY_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("VIDEO_STORAGE_DIR (app.video-storage.dir) must contain 'videos' as a directory,"
                            + " not a file or a symbolic link.");
        }

        @Test
        void startupRejectsAnIncomingDirectoryThatIsALink() throws IOException {
            Path newRoot = Files.createDirectory(outside.resolve("root"));
            Files.createSymbolicLink(newRoot.resolve(INCOMING_DIRECTORY), Files.createDirectory(outside.resolve("elsewhere")));

            assertThatThrownBy(() -> new LocalVideoFileStorage(newRoot, ANY_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("must contain '.incoming' as a directory");
        }

        @Test
        void theRootItselfMayBeALinkChosenByTheOperator() throws IOException {
            Path realRoot = Files.createDirectory(outside.resolve("real"));
            Path linkedRoot = Files.createSymbolicLink(outside.resolve("linked"), realRoot);
            LocalVideoFileStorage linked = TestVideoStorage.in(linkedRoot);
            StorageKey key = newKey(VideoFormat.MP4);

            linked.store(key, new PatternStream(5), NO_LIMIT);

            assertThat(realRoot.resolve(key.value())).exists();
        }
    }

    @Nested
    class OpenAndDelete {

        @Test
        void openReturnsAReadableResourceWithTheStoredBytes() throws IOException {
            StorageKey key = newKey(VideoFormat.WEBM);
            storage.store(key, new ByteArrayInputStream("playable".getBytes(UTF_8)), NO_LIMIT);

            Resource resource = storage.open(key);

            assertThat(resource.contentLength()).isEqualTo(8);
            try (InputStream in = resource.getInputStream()) {
                assertThat(in.readAllBytes()).isEqualTo("playable".getBytes(UTF_8));
            }
        }

        @Test
        void openFailsForAMissingFile() {
            StorageKey key = newKey(VideoFormat.MP4);

            assertThatThrownBy(() -> storage.open(key))
                    .isExactlyInstanceOf(VideoStorageException.class)
                    .hasMessage("no stored file for storage key " + key);
        }

        @Test
        void openRejectsADirectoryUnderTheKey() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            Files.createDirectory(pathOf(key));

            assertThatThrownBy(() -> storage.open(key))
                    .hasMessage("the stored file for storage key " + key + " is not a regular file");
        }

        @Test
        void deleteRemovesTheFileAndIsIdempotent() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new PatternStream(3), NO_LIMIT);

            storage.delete(key);
            assertThat(pathOf(key)).doesNotExist();
            assertThatNoException().isThrownBy(() -> storage.delete(key));
        }

        @Test
        void deleteReportsAFileThatCannotBeDeleted() throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path videos = root.resolve(VIDEOS_DIRECTORY);
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new PatternStream(3), NO_LIMIT);
            Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                assertThatThrownBy(() -> storage.delete(key))
                        .isExactlyInstanceOf(VideoStorageException.class)
                        .hasMessage("could not delete the stored file for storage key " + key)
                        .hasCauseInstanceOf(IOException.class);
            } finally {
                Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            assertThat(pathOf(key)).exists();
        }

        /** The temporary name of a stored file could not be removed, or came back after a power cut. */
        @Test
        void deleteAlsoRemovesASecondNameOfTheFileAndNoOtherUpload() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new PatternStream(3), NO_LIMIT);
            Path secondName = root.resolve(INCOMING_DIRECTORY).resolve(UUID.randomUUID() + ".part");
            Path runningUpload = root.resolve(INCOMING_DIRECTORY).resolve(UUID.randomUUID() + ".part");
            Path link = root.resolve(INCOMING_DIRECTORY).resolve(UUID.randomUUID() + ".part");
            Files.createLink(secondName, pathOf(key));
            Files.writeString(runningUpload, "an upload that is running");
            Files.createSymbolicLink(link, pathOf(key));

            storage.delete(key);

            assertThat(pathOf(key)).doesNotExist();
            assertThat(secondName).doesNotExist();
            assertThat(runningUpload).exists();
            assertThat(link).isSymbolicLink();
        }

        /** Otherwise nobody could tell any more that the second name belongs to this file. */
        @Test
        void aFileWhoseSecondNameCannotBeRemovedKeepsItsOwnName() throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new PatternStream(3), NO_LIMIT);
            Path incoming = root.resolve(INCOMING_DIRECTORY);
            Files.createLink(incoming.resolve(UUID.randomUUID() + ".part"), pathOf(key));
            Files.setPosixFilePermissions(incoming, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                assertThatThrownBy(() -> storage.delete(key)).isExactlyInstanceOf(VideoStorageException.class);
            } finally {
                Files.setPosixFilePermissions(incoming, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            assertThat(pathOf(key)).exists();
        }

        /** The disk is gone, or an empty directory is in its place: the file may still exist elsewhere. */
        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void aMissingFileIsNotDeletedIfTheDirectoryIsNotTheSame(boolean anotherIsInItsPlace) throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new PatternStream(3), NO_LIMIT);
            Path videos = root.resolve(VIDEOS_DIRECTORY);
            Path disconnected = root.resolve("disconnected");
            Files.move(videos, disconnected);
            if (anotherIsInItsPlace) {
                Files.createDirectory(videos);
            }

            assertThatThrownBy(() -> storage.delete(key))
                    .isExactlyInstanceOf(VideoStorageException.class)
                    .hasMessage("could not delete the stored file for storage key " + key);

            Files.deleteIfExists(videos);
            Files.move(disconnected, videos);
            storage.delete(key);
            assertThat(pathOf(key)).doesNotExist();
        }

        /** Two disks that were prepared in the same way can even have the same directory numbers. */
        @ParameterizedTest
        @ValueSource(strings = {"another", "damaged", "none"})
        void withAnotherIdentifierNothingIsStoredOrDeleted(String identifier) throws IOException {
            StorageKey stored = newKey(VideoFormat.MP4);
            StorageKey refused = newKey(VideoFormat.MP4);
            storage.store(stored, new PatternStream(3), NO_LIMIT);
            Path idFile = root.resolve(".storage-id");
            switch (identifier) {
                case "another" -> Files.writeString(idFile, UUID.randomUUID().toString());
                case "damaged" -> Files.writeString(idFile, "damaged");
                default -> Files.delete(idFile);
            }

            assertThatThrownBy(() -> storage.delete(stored)).isExactlyInstanceOf(VideoStorageException.class);
            assertThatThrownBy(() -> storage.store(refused, new PatternStream(3), NO_LIMIT))
                    .isExactlyInstanceOf(VideoStorageException.class);

            assertThat(pathOf(stored)).exists();
            assertThat(pathOf(refused)).doesNotExist();
            assertThat(incomingFiles()).isEmpty();
        }

        /** The first check has passed. Flushing the directory is the last step before the second one. */
        @Test
        void aStorageThatIsReplacedDuringTheDeletionIsNoticed() {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new PatternStream(3), NO_LIMIT);

            try (MockedStatic<StorageDirectories> directories = mockStatic(StorageDirectories.class)) {
                directories.when(() -> StorageDirectories.force(root.toRealPath().resolve(VIDEOS_DIRECTORY)))
                        .then(flush -> Files.writeString(root.resolve(".storage-id"), UUID.randomUUID().toString()));

                assertThatThrownBy(() -> storage.delete(key)).isExactlyInstanceOf(VideoStorageException.class);
            }
            assertThat(pathOf(key)).doesNotExist();
        }

        /** The check comes before the deletion too: afterwards the file outside would be gone. */
        @Test
        void aLinkThatReplacedTheDirectoryIsNotFollowed(@TempDir Path outside) throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new PatternStream(3), NO_LIMIT);
            Path fileOutside = Files.writeString(outside.resolve(pathOf(key).getFileName()), "not ours");
            Path videos = root.resolve(VIDEOS_DIRECTORY);
            Files.move(videos, root.resolve("moved"));
            Files.createSymbolicLink(videos, outside);

            assertThatThrownBy(() -> storage.delete(key)).isExactlyInstanceOf(VideoStorageException.class);

            assertThat(fileOutside).hasContent("not ours");
        }

        @Test
        void deleteLeavesOtherFilesAlone() throws IOException {
            StorageKey kept = newKey(VideoFormat.MP4);
            StorageKey removed = newKey(VideoFormat.MP4);
            storage.store(kept, new PatternStream(3), NO_LIMIT);
            storage.store(removed, new PatternStream(3), NO_LIMIT);

            storage.delete(removed);

            assertThat(pathOf(kept)).exists();
        }

        @Test
        void requiresAKey() {
            assertThatThrownBy(() -> storage.open(null)).isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> storage.delete(null)).isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> storage.store(null, new PatternStream(1), 1))
                    .isInstanceOf(NullPointerException.class);
            assertThatThrownBy(() -> storage.store(newKey(VideoFormat.MP4), null, 1))
                    .isInstanceOf(NullPointerException.class);
        }
    }

    @Nested
    class PathResolution {

        @ParameterizedTest
        @ValueSource(strings = {"../escape.mp4", "../../etc/passwd", "a/../../escape.mp4", ".", ""})
        void rejectsAnyPathOutsideTheDirectory(String relativePath) {
            Path directory = root.resolve(VIDEOS_DIRECTORY);

            assertThatThrownBy(() -> LocalVideoFileStorage.resolveInside(directory, relativePath))
                    .isExactlyInstanceOf(VideoStorageException.class)
                    .hasMessage("storage key resolves outside the storage directory");
        }

        @Test
        void resolvesAFileNameInsideTheDirectory() {
            Path directory = root.resolve(VIDEOS_DIRECTORY);

            assertThat(LocalVideoFileStorage.resolveInside(directory, "a.mp4")).isEqualTo(directory.resolve("a.mp4"));
        }
    }

    @Nested
    class Leftovers {

        private static final String LEFTOVER = "0f8fad5b-d9cb-469f-a165-70867728950e.part";

        @Test
        void removesWhatAnEarlierRunLeftBehindAndKeepsTheVideos(CapturedOutput output) throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new ByteArrayInputStream("kept".getBytes(UTF_8)), NO_LIMIT);
            Files.writeString(incoming(LEFTOVER), "half a video");

            storage.removeLeftovers();

            assertThat(incomingFiles()).isEmpty();
            assertThat(pathOf(key)).hasContent("kept");
            assertThat(output).contains("Removed 1 temporary file(s) of an earlier run from .incoming");
        }

        /** Otherwise the content would stay on the disk after the video is deleted. */
        @Test
        void removesASecondNameOfAStoredVideoAndNotItsContent() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new ByteArrayInputStream("kept".getBytes(UTF_8)), NO_LIMIT);
            Files.createLink(incoming(LEFTOVER), pathOf(key));

            storage.removeLeftovers();

            assertThat(incomingFiles()).isEmpty();
            assertThat(pathOf(key)).hasContent("kept");
            assertThat(Files.getAttribute(pathOf(key), "unix:nlink")).isEqualTo(1);
        }

        @ParameterizedTest
        @ValueSource(strings = {"notes.txt", "holiday.part", LEFTOVER + ".bak", "x" + LEFTOVER, ".DS_Store"})
        void aFileThatTheBackendDidNotNameStays(String name, CapturedOutput output) throws IOException {
            Files.writeString(incoming(name), "not ours");

            storage.removeLeftovers();

            assertThat(incoming(name)).hasContent("not ours");
            assertThat(output).doesNotContain("temporary file(s)");
        }

        @Test
        void aLinkIsRemovedAndNeverItsTarget() throws IOException {
            Path target = Files.writeString(root.resolve("elsewhere"), "not ours");
            Files.createSymbolicLink(incoming(LEFTOVER), target);

            storage.removeLeftovers();

            assertThat(incomingFiles()).isEmpty();
            assertThat(target).hasContent("not ours");
        }

        @Test
        void aLeftoverThatCannotBeRemovedIsLoggedWithoutItsPathAndTheOthersAreRemoved(CapturedOutput output)
                throws IOException {
            Files.createDirectories(incoming(LEFTOVER).resolve("not empty"));
            Files.writeString(incoming("7c9e6679-7425-40de-944b-e07fc1f90ae7.part"), "half a video");

            storage.removeLeftovers();

            assertThat(incomingFiles()).containsExactly(incoming(LEFTOVER));
            // The whole message, so nothing like the path of the directory was added.
            assertThat(LogEvents.of(output).events()).extracting(LogEvents.Event::message)
                    .contains("Could not remove the temporary file " + LEFTOVER
                            + ": java.nio.file.DirectoryNotEmptyException");
        }

        @Test
        void aDirectoryThatCannotBeReadDoesNotStopTheStart(CapturedOutput output) throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path incoming = root.resolve(INCOMING_DIRECTORY);
            Files.setPosixFilePermissions(incoming, PosixFilePermissions.fromString("-wx------"));
            try {
                assertThatNoException().isThrownBy(storage::removeLeftovers);
            } finally {
                Files.setPosixFilePermissions(incoming, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            assertThat(output).contains("Could not look for temporary files in .incoming: ");
        }

        private Path incoming(String name) {
            return root.resolve(INCOMING_DIRECTORY).resolve(name);
        }
    }

    @Nested
    class Startup {

        @Test
        void createsTheLayoutAndLeavesNoProbeFiles() throws IOException {
            Path newRoot = root.resolve("fresh").resolve("nested");

            TestVideoStorage.in(newRoot);

            assertThat(newRoot.resolve(VIDEOS_DIRECTORY)).isEmptyDirectory();
            assertThat(newRoot.resolve(INCOMING_DIRECTORY)).isEmptyDirectory();
        }

        @Test
        void keepsFilesThatAreAlreadyStored() throws IOException {
            StorageKey key = newKey(VideoFormat.MP4);
            storage.store(key, new ByteArrayInputStream("kept".getBytes(UTF_8)), NO_LIMIT);

            LocalVideoFileStorage restarted = TestVideoStorage.in(root);

            try (InputStream in = restarted.open(key).getInputStream()) {
                assertThat(in.readAllBytes()).isEqualTo("kept".getBytes(UTF_8));
            }
        }

        @Test
        void resolvesARelativeRootAgainstTheWorkingDirectory() throws IOException {
            Path relative = Path.of("target", "storage-test-" + VideoId.newId());
            try {
                TestVideoStorage.in(relative);

                assertThat(Path.of("").toAbsolutePath().resolve(relative).resolve(VIDEOS_DIRECTORY)).isDirectory();
            } finally {
                deleteTree(relative);
            }
        }

        @Test
        void rejectsARootThatIsAFile() throws IOException {
            Path file = Files.writeString(root.resolve("not-a-directory"), "x");

            assertThatThrownBy(() -> new LocalVideoFileStorage(file, ANY_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("VIDEO_STORAGE_DIR (app.video-storage.dir) must be a directory that can be created"
                            + " and read.");
        }

        @Test
        void rejectsARootWithoutWritePermission() throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path readOnly = Files.createDirectory(root.resolve("read-only"));
            Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                assertThatThrownBy(() -> new LocalVideoFileStorage(readOnly, ANY_ID))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("VIDEO_STORAGE_DIR (app.video-storage.dir) must be a writable directory.");
            } finally {
                Files.setPosixFilePermissions(readOnly, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        }

        @Test
        void rejectsAnIncomingDirectoryWithoutWritePermission() throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path readOnly = Files.createDirectory(root.resolve("read-only"));
            Files.createDirectory(readOnly.resolve(VIDEOS_DIRECTORY));
            Files.createDirectory(readOnly.resolve(INCOMING_DIRECTORY));
            Files.setPosixFilePermissions(readOnly.resolve(INCOMING_DIRECTORY), PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                assertThatThrownBy(() -> new LocalVideoFileStorage(readOnly, ANY_ID))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("VIDEO_STORAGE_DIR (app.video-storage.dir) must be writable and support hard"
                                + " links between its subdirectories.");
            } finally {
                Files.setPosixFilePermissions(readOnly.resolve(INCOMING_DIRECTORY), PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        }

        /** The probe file can be created in .incoming/ but not linked into videos/. */
        @Test
        void rejectsAVideosDirectoryWithoutWritePermissionAndLeavesNoProbeFile() throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path newRoot = Files.createDirectory(root.resolve("read-only-videos"));
            Path videos = Files.createDirectory(newRoot.resolve(VIDEOS_DIRECTORY));
            Path incoming = Files.createDirectory(newRoot.resolve(INCOMING_DIRECTORY));
            Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("r-xr-xr-x"));
            try {
                assertThatThrownBy(() -> new LocalVideoFileStorage(newRoot, ANY_ID))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("VIDEO_STORAGE_DIR (app.video-storage.dir) must be writable and support hard"
                                + " links between its subdirectories.");
            } finally {
                Files.setPosixFilePermissions(videos, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            assertThat(incoming).isEmptyDirectory();
        }

        /** An upload would otherwise fail only after its whole content was received. */
        @ParameterizedTest
        @ValueSource(strings = {".", VIDEOS_DIRECTORY})
        void rejectsADirectoryThatCannotBeSynchronized(String unreadable) throws IOException {
            assumeFalse("root".equals(System.getProperty("user.name")), "root ignores file permissions");
            Path directory = root.resolve(unreadable);
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("-wx------"));
            try {
                assertThatThrownBy(() -> new LocalVideoFileStorage(root, ANY_ID))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("VIDEO_STORAGE_DIR (app.video-storage.dir) must support synchronizing its"
                                + " directories with the disk.");
            } finally {
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
        }

        @Test
        void messagesNeverContainTheConfiguredPath() throws IOException {
            Path file = Files.writeString(root.resolve("not-a-directory"), "x");
            StorageKey key = newKey(VideoFormat.MP4);

            List<String> paths = List.of(root.toString(), root.toRealPath().toString());

            Throwable startup = catchThrowable(() -> new LocalVideoFileStorage(file, ANY_ID));
            Throwable open = catchThrowable(() -> storage.open(key));

            assertThat(List.of(startup.getMessage(), open.getMessage()))
                    .noneMatch(message -> paths.stream().anyMatch(message::contains));
        }
    }

    private StorageKey newKey(VideoFormat format) {
        return StorageKey.forVideo(VideoId.newId(), format);
    }

    private Path pathOf(StorageKey key) {
        return root.resolve(key.value());
    }

    private List<Path> incomingFiles() throws IOException {
        try (Stream<Path> files = Files.list(root.resolve(INCOMING_DIRECTORY))) {
            return files.toList();
        }
    }

    private static boolean succeeded(Future<Long> future) {
        try {
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return true;
        } catch (ExecutionException ex) {
            assertThat(ex.getCause()).isExactlyInstanceOf(VideoFileExistsException.class)
                    .hasMessageStartingWith("a file already exists for storage key");
            return false;
        } catch (Exception ex) {
            throw new AssertionError("store did not finish", ex);
        }
    }

    private static long crc(InputStream in) throws IOException {
        CRC32 crc = new CRC32();
        try (in) {
            byte[] buffer = new byte[8192];
            for (int read; (read = in.read(buffer)) > 0; ) {
                crc.update(buffer, 0, read);
            }
        }
        return crc.getValue();
    }

    private static void deleteTree(Path directory) throws IOException {
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
        }
    }

    /** Generates {@code length} bytes on the fly (never held in memory) and counts what was read. */
    private static final class PatternStream extends InputStream {

        /**
         * A prime, so it does not divide the storage's power-of-two buffer size: neighbouring full
         * buffers start at different points of the pattern and hold different bytes. A copy that
         * wrote one buffer twice and skipped the next would leave the size right but change the
         * content, and with it the CRC the tests compare.
         */
        private static final int PERIOD = 251;

        private final long length;
        private long position;

        PatternStream(long length) {
            this.length = length;
        }

        long bytesRead() {
            return position;
        }

        @Override
        public int read() {
            return position < length ? (int) (position++ % PERIOD) : -1;
        }

        @Override
        public int read(byte[] buffer, int offset, int count) {
            if (position >= length) {
                return -1;
            }
            int n = (int) Math.min(count, length - position);
            for (int i = 0; i < n; i++) {
                buffer[offset + i] = (byte) (position++ % PERIOD);
            }
            return n;
        }
    }

    /** Delivers some bytes, then fails like a dropped connection. */
    private static final class FailingStream extends InputStream {

        private final PatternStream prefix;
        private final IOException failure;

        FailingStream(long prefixLength, IOException failure) {
            this.prefix = new PatternStream(prefixLength);
            this.failure = failure;
        }

        @Override
        public int read() throws IOException {
            int value = prefix.read();
            if (value < 0) {
                throw failure;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int count) throws IOException {
            int read = prefix.read(buffer, offset, count);
            if (read < 0) {
                throw failure;
            }
            return read;
        }
    }

    /**
     * Delivers {@code first}, then blocks on the next read until resumed, then delivers {@code rest}.
     * When it reports paused, {@code first} has been handed over and written.
     */
    private static final class PausingStream extends InputStream {

        private final ByteArrayInputStream first;
        private final ByteArrayInputStream rest;
        private final CountDownLatch paused = new CountDownLatch(1);
        private final CountDownLatch resumed = new CountDownLatch(1);

        PausingStream(byte[] first, byte[] rest) {
            this.first = new ByteArrayInputStream(first);
            this.rest = new ByteArrayInputStream(rest);
        }

        void awaitPaused() throws InterruptedException {
            assertThat(paused.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).as("store reached the pause").isTrue();
        }

        void resume() {
            resumed.countDown();
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int count) throws IOException {
            if (first.available() > 0) {
                return first.read(buffer, offset, count);
            }
            paused.countDown();
            try {
                if (!resumed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IOException("test stream was never resumed");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", ex);
            }
            return rest.read(buffer, offset, count);
        }
    }

    private static final class CloseTrackingStream extends ByteArrayInputStream {

        private boolean closed;

        CloseTrackingStream(byte[] bytes) {
            super(bytes);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
