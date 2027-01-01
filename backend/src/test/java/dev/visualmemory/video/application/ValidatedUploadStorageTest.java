package dev.visualmemory.video.application;

import static dev.visualmemory.video.application.TestVideoContent.mp4;
import static dev.visualmemory.video.application.TestVideoContent.webm;
import static dev.visualmemory.video.application.VideoUploadValidator.PREFIX_BYTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.video.application.TestVideoContent.TrackingStream;
import dev.visualmemory.video.application.TestVideoContent.TricklingStream;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.infrastructure.LocalVideoFileStorage;
import dev.visualmemory.video.infrastructure.TestVideoStorage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The validator's output stored by the real local storage (in a temporary directory): the stored
 * file is byte-for-byte the uploaded content, and the size limit covers the replayed prefix too.
 */
class ValidatedUploadStorageTest {

    private static final long NO_LIMIT = Long.MAX_VALUE;

    @TempDir
    private Path root;

    private final VideoUploadValidator validator = new VideoUploadValidator();
    private LocalVideoFileStorage storage;

    @BeforeEach
    void setUp() {
        storage = TestVideoStorage.in(root);
    }

    @Test
    void theStoredFileIsExactlyTheUploadedContent() throws IOException {
        byte[] original = mp4(5 * PREFIX_BYTES + 123);
        TrackingStream callerStream = new TrackingStream(original);
        ValidatedVideoUpload upload = validator.validate("Lecture", "video/mp4", callerStream);
        StorageKey key = StorageKey.forVideo(VideoId.newId(), upload.format());

        long size = storage.store(key, upload.content(), NO_LIMIT);

        assertThat(size).isEqualTo(original.length);
        assertThat(Files.readAllBytes(root.resolve(key.value()))).isEqualTo(original);
        assertThat(callerStream.closed).as("the caller still owns its stream").isFalse();
    }

    @Test
    void aSlowStreamIsStoredWithoutLosingBytes() throws IOException {
        byte[] original = webm(2 * PREFIX_BYTES + 5);
        ValidatedVideoUpload upload = validator.validate("Lecture", "video/webm", new TricklingStream(original, 3));
        StorageKey key = StorageKey.forVideo(VideoId.newId(), upload.format());

        storage.store(key, upload.content(), NO_LIMIT);

        assertThat(Files.readAllBytes(root.resolve(key.value()))).isEqualTo(original);
    }

    @Test
    void theSizeLimitCountsThePrefixAndRejectsAnOversizedUpload() throws IOException {
        byte[] original = mp4(PREFIX_BYTES + 1);
        ValidatedVideoUpload upload = validator.validate("Lecture", "video/mp4", new TrackingStream(original));
        StorageKey key = StorageKey.forVideo(VideoId.newId(), upload.format());

        assertThatThrownBy(() -> storage.store(key, upload.content(), PREFIX_BYTES))
                .isInstanceOf(VideoFileTooLargeException.class);

        assertThat(root.resolve(key.value())).doesNotExist();
        try (Stream<Path> incoming = Files.list(root.resolve(".incoming"))) {
            assertThat(incoming).isEmpty();
        }
    }

    @Test
    void anUploadOfExactlyTheLimitIsStored() throws IOException {
        byte[] original = mp4(PREFIX_BYTES + 1);
        ValidatedVideoUpload upload = validator.validate("Lecture", "video/mp4", new TrackingStream(original));
        StorageKey key = StorageKey.forVideo(VideoId.newId(), upload.format());

        try (InputStream content = upload.content()) {
            assertThat(storage.store(key, content, original.length)).isEqualTo(original.length);
        }
    }
}
