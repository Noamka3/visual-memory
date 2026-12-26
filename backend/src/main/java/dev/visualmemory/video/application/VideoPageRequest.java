package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.VideoFilter;
import dev.visualmemory.video.domain.VideoRepository;
import java.util.Objects;

/**
 * Which page of the catalog to read: a zero-based page number, a page size and which videos count.
 *
 * <p>Three limits, checked here so that no caller can ask the database for more:
 * <ul>
 *   <li>{@code page} is not negative;</li>
 *   <li>{@code size} is from 1 to {@link #MAX_SIZE};</li>
 *   <li>the offset ({@code page * size}) is at most {@link #MAX_OFFSET}.</li>
 * </ul>
 *
 * <p>The offset limit bounds how far into the catalog paging can reach: at most the first
 * {@code MAX_OFFSET + MAX_SIZE} videos. A larger catalog still reports its real size and page
 * count ({@link VideoPage}), but the pages beyond the limit cannot be requested.
 */
public record VideoPageRequest(int page, int size, VideoFilter filter) {

    public static final int DEFAULT_PAGE = 0;
    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = VideoRepository.MAX_PAGE_SIZE;
    /** The largest number of videos a request may skip. */
    public static final int MAX_OFFSET = 10_000;

    /** A page of all videos. */
    public VideoPageRequest(int page, int size) {
        this(page, size, VideoFilter.all());
    }

    public VideoPageRequest {
        Objects.requireNonNull(filter, "filter is required");
        if (!isWithinLimits(page, size)) {
            throw new IllegalArgumentException("page, size or their offset is outside the allowed range");
        }
    }

    /** Whether the values pass all three limits. Takes {@code long}s, so the offset cannot overflow. */
    public static boolean isWithinLimits(long page, long size) {
        return page >= 0 && size >= 1 && size <= MAX_SIZE && page <= MAX_OFFSET && page * size <= MAX_OFFSET;
    }

    public int offset() {
        return page * size;
    }
}
