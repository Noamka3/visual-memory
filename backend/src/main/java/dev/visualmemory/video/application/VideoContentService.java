package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import java.io.IOException;
import java.util.Objects;
import org.springframework.core.io.Resource;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Finds the stored file of a video so that it can be sent to a client.
 *
 * <p>The database is used for one lookup only, in a transaction of its own ({@link SnapshotRead})
 * that has ended, with its connection back in the pool, before this method returns: sending a
 * video can take as long as the client likes and must not hold a connection or a transaction.
 * For the same reason the service refuses to run inside a caller's transaction. The lookup does
 * not rely on the repository's own declarative transaction, with which a connection lost during
 * the query is reported as the failure of the rollback that follows it.
 *
 * <p>The file's path comes only from the storage key recorded at upload, never from the request.
 * The file is checked before anything is sent: it must exist, be a regular file and have exactly
 * the recorded size. The check and the later read are separate steps, so a file replaced in
 * between is not detected here (see ARCHITECTURE §11.7).
 */
public class VideoContentService {

    private final VideoRepository videos;
    private final VideoFileStorage storage;
    private final SnapshotRead snapshot;

    public VideoContentService(
            VideoRepository videos, VideoFileStorage storage, PlatformTransactionManager transactionManager) {
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.storage = Objects.requireNonNull(storage, "video file storage is required");
        this.snapshot = new SnapshotRead(transactionManager);
    }

    /**
     * @throws VideoNotFoundException           if no video has this id
     * @throws VideoContentUnavailableException if the video exists but its file cannot be served
     */
    public VideoContent locate(VideoId id) {
        Objects.requireNonNull(id, "video id is required");
        Video video = snapshot.read(() -> videos.findById(id)).orElseThrow(VideoNotFoundException::new);
        Resource file;
        long storedBytes;
        try {
            file = storage.open(video.storageKey());
            storedBytes = file.contentLength();
        } catch (VideoStorageException | IOException ex) {
            throw new VideoContentUnavailableException("the stored file cannot be read", ex);
        }
        if (storedBytes != video.sizeBytes()) {
            throw new VideoContentUnavailableException("the stored file's size differs from the recorded size");
        }
        return new VideoContent(file, video.format(), storedBytes);
    }
}
