package dev.visualmemory.video.domain;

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

    /**
     * One page of videos, ordered by creation time, newest first, then by id ascending, so the
     * order is stable when two videos share a creation time. The order is fixed: callers cannot choose a
     * sort column.
     *
     * @param offset number of videos to skip; must not be negative
     * @param limit  maximum number of videos to return; from 1 to {@link #MAX_PAGE_SIZE}.
     *               An out-of-range offset or limit is a programming error (callers validate
     *               paging input first) and fails with an unchecked exception.
     */
    List<Video> findNewestFirst(int offset, int limit);

    long count();
}
