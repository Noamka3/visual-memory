package dev.visualmemory.video.domain;

import dev.visualmemory.folder.domain.FolderId;
import java.util.List;
import java.util.Optional;

/** Port for storing videos; implemented in the infrastructure layer. */
public interface VideoRepository {

    /**
     * The most videos one page may hold. Bounds every listing query, so no caller can load the
     * whole table at once; the listing API uses the same limit.
     */
    int MAX_PAGE_SIZE = 100;

    /** Inserts a new video. Fails if a video with the same id or storage key exists. */
    void add(Video video);

    Optional<Video> findById(VideoId id);

    /** The video, locked until the caller's transaction ends, so that nothing changes it meanwhile. */
    Optional<Video> findAndLock(VideoId id);

    /**
     * One page of the videos that the filter lets through, ordered by creation time, newest first,
     * then by id ascending, so the order is stable when two videos share a creation time. The order
     * is fixed: callers cannot choose a sort column.
     *
     * @param offset number of videos to skip; must not be negative
     * @param limit  maximum number of videos to return; from 1 to {@link #MAX_PAGE_SIZE}.
     *               An out-of-range offset or limit is a programming error (callers validate
     *               paging input first) and fails with an unchecked exception.
     */
    List<Video> findNewestFirst(VideoFilter filter, int offset, int limit);

    long count(VideoFilter filter);

    /**
     * Moves a video to a folder, or to none for {@code null}. The folder must exist.
     *
     * @return false if there is no such video
     */
    boolean moveTo(VideoId id, FolderId folderId);

    /** @return false if there is no such video */
    boolean rename(VideoId id, VideoTitle title);

    /** Deletes the video's row. Fails if the video still has ingestion jobs. */
    void delete(VideoId id);
}
