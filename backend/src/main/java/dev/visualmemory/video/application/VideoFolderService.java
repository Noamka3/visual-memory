package dev.visualmemory.video.application;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.folder.domain.FolderNotFoundException;
import dev.visualmemory.folder.domain.FolderRepository;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import java.util.Objects;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Moves videos between folders. */
public class VideoFolderService {

    private final VideoRepository videos;
    private final FolderRepository folders;
    private final TransactionTemplate transaction;

    public VideoFolderService(
            VideoRepository videos, FolderRepository folders, PlatformTransactionManager transactionManager) {
        this.videos = Objects.requireNonNull(videos, "video repository is required");
        this.folders = Objects.requireNonNull(folders, "folder repository is required");
        this.transaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transaction manager is required"));
    }

    /**
     * Puts a video into a folder, wherever it was before.
     *
     * @param folderId a course or a folder; {@code null} takes the video out of its folder
     */
    public void move(VideoId videoId, FolderId folderId) {
        transaction.executeWithoutResult(status -> {
            if (folderId != null) {
                // The lock keeps the folder from being deleted before the video is in it.
                folders.findAndLock(folderId).orElseThrow(FolderNotFoundException::new);
            }
            boolean videoExists = videos.moveTo(videoId, folderId);
            if (!videoExists) {
                throw new VideoNotFoundException();
            }
        });
    }
}
