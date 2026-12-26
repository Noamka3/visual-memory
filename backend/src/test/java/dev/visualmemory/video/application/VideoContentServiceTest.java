package dev.visualmemory.video.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoFilter;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** The service's decisions with in-memory collaborators; real storage and HTTP are in VideoContentHttpTest. */
class VideoContentServiceTest {

    private static final int SIZE = 10;

    private final List<String> calls = new ArrayList<>();
    private final FakeVideos videos = new FakeVideos();
    private final FakeStorage storage = new FakeStorage();
    private final FakeTransactions transactions = new FakeTransactions();
    private final VideoContentService service = new VideoContentService(videos, storage, transactions);

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @ParameterizedTest
    @EnumSource(VideoFormat.class)
    void aVideoWhoseFileMatchesItsRecordIsLocatedWithoutBeingRead(VideoFormat format) {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("Lecture"), format, SIZE, Instant.EPOCH);
        videos.byId = Optional.of(video);

        VideoContent content = service.locate(video.id());

        assertThat(content.file()).isSameAs(storage.file);
        assertThat(content.format()).isEqualTo(format);
        assertThat(content.sizeBytes()).isEqualTo(SIZE);
        assertThat(calls).as("the transaction ends before the file is touched").containsExactly(
                "begin", "findById " + video.id(), "commit", "open " + video.storageKey(), "contentLength");
        assertThat(transactions.definition.isReadOnly()).isTrue();
    }

    @Test
    void anUnknownIdIsNotFoundAndStorageIsNotTouched() {
        VideoId id = VideoId.newId();

        assertThatThrownBy(() -> service.locate(id)).isInstanceOf(VideoNotFoundException.class);
        assertThat(calls).containsExactly("begin", "findById " + id, "commit");
    }

    @Test
    void aRecordWhoseFileStorageCannotOpenIsUnavailableNotNotFound() {
        Video video = stored();
        VideoStorageException cause = new VideoStorageException("no stored file");
        storage.openFailure = cause;

        assertThatThrownBy(() -> service.locate(video.id()))
                .isInstanceOf(VideoContentUnavailableException.class).hasCause(cause);
    }

    @Test
    void aFileWhoseSizeCannotBeReadIsUnavailable() {
        Video video = stored();
        IOException cause = new IOException("disk");
        storage.lengthFailure = cause;

        assertThatThrownBy(() -> service.locate(video.id()))
                .isInstanceOf(VideoContentUnavailableException.class).hasCause(cause);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1, SIZE - 1, SIZE + 1, Long.MAX_VALUE})
    void aFileWhoseSizeDiffersFromTheRecordIsUnavailable(long actual) {
        Video video = stored();
        storage.length = actual;

        assertThatThrownBy(() -> service.locate(video.id())).isInstanceOf(VideoContentUnavailableException.class);
        assertThat(calls).doesNotContain("getInputStream");
    }

    @Test
    void otherFailuresAreNotDisguisedAsMissingContent() {
        Video video = stored();
        storage.openFailure = new IllegalStateException("bug");

        assertThatThrownBy(() -> service.locate(video.id())).isSameAs(storage.openFailure);
    }

    /** Content is sent after this call; a caller's transaction would stay open for the whole transfer. */
    @Test
    void itRefusesToRunInsideATransaction() {
        Video video = stored();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertThatThrownBy(() -> service.locate(video.id())).isInstanceOf(IllegalStateException.class);
        assertThat(calls).isEmpty();
    }

    /**
     * When the connection is lost during the lookup, the rollback fails too. The lookup's failure
     * says what happened (and carries the SQLSTATE that makes it a 503); the rollback's must not
     * replace it.
     */
    @Test
    void aFailedLookupIsReportedEvenWhenTheRollbackFailsToo() {
        RuntimeException lookupFailure = new IllegalStateException("connection lost");
        RuntimeException rollbackFailure = new IllegalStateException("connection is closed");
        videos.failure = lookupFailure;
        transactions.rollbackFailure = rollbackFailure;
        VideoId id = VideoId.newId();

        assertThatThrownBy(() -> service.locate(id)).isSameAs(lookupFailure);
        assertThat(lookupFailure.getSuppressed()).containsExactly(rollbackFailure);
        assertThat(calls).containsExactly("begin", "findById " + id, "rollback");
    }

    @Test
    void theIdAndTheCollaboratorsAreRequired() {
        assertThatThrownBy(() -> service.locate(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new VideoContentService(null, storage, transactions)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new VideoContentService(videos, null, transactions)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new VideoContentService(videos, storage, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void contentHasAFileAFormatAndAtLeastOneByte() {
        Resource file = new ByteArrayResource(new byte[1]);

        assertThatThrownBy(() -> new VideoContent(null, VideoFormat.MP4, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new VideoContent(file, null, 1)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new VideoContent(file, VideoFormat.MP4, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new VideoContent(file, VideoFormat.MP4, 1).sizeBytes()).isEqualTo(1);
    }

    private Video stored() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("Lecture"), VideoFormat.MP4, SIZE, Instant.EPOCH);
        videos.byId = Optional.of(video);
        return video;
    }

    private final class FakeVideos implements VideoRepository {

        private Optional<Video> byId = Optional.empty();
        private RuntimeException failure;

        @Override
        public void add(Video video) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Video> findById(VideoId id) {
            calls.add("findById " + id);
            if (failure != null) {
                throw failure;
            }
            return byId.filter(video -> video.id().equals(id));
        }

        @Override
        public List<Video> findNewestFirst(VideoFilter filter, int offset, int limit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long count(VideoFilter filter) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean rename(VideoId id, VideoTitle title) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean moveTo(VideoId id, FolderId folderId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Video> findAndLock(VideoId id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(VideoId id) {
            throw new UnsupportedOperationException();
        }
    }

    private final class FakeTransactions implements PlatformTransactionManager {

        private TransactionDefinition definition;
        private RuntimeException rollbackFailure;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            this.definition = definition;
            calls.add("begin");
            return new SimpleTransactionStatus(true);
        }

        @Override
        public void commit(TransactionStatus status) {
            calls.add("commit");
        }

        @Override
        public void rollback(TransactionStatus status) {
            calls.add("rollback");
            if (rollbackFailure != null) {
                throw rollbackFailure;
            }
        }
    }

    private final class FakeStorage implements VideoFileStorage {

        private long length = SIZE;
        private RuntimeException openFailure;
        private IOException lengthFailure;
        private final Resource file = new AbstractResource() {
            @Override
            public String getDescription() {
                return "fake stored file";
            }

            @Override
            public long contentLength() throws IOException {
                calls.add("contentLength");
                if (lengthFailure != null) {
                    throw lengthFailure;
                }
                return length;
            }

            @Override
            public InputStream getInputStream() {
                calls.add("getInputStream");
                throw new AssertionError("locating a video must not read its file");
            }
        };

        @Override
        public long store(StorageKey key, InputStream content, long maxBytes) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Resource open(StorageKey key) {
            calls.add("open " + key);
            if (openFailure != null) {
                throw openFailure;
            }
            return file;
        }

        @Override
        public void delete(StorageKey key) {
            throw new UnsupportedOperationException();
        }
    }
}
