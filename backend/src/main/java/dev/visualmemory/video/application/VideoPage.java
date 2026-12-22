package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.Video;
import java.util.List;
import java.util.Objects;

/**
 * One page of the catalog, newest first, with the size of the whole catalog.
 *
 * <p>{@code totalItems} and {@link #totalPages()} describe the catalog, not what paging can
 * reach: pages whose offset is beyond {@link VideoPageRequest#MAX_OFFSET} exist in the count but
 * cannot be requested.
 */
public record VideoPage(List<Video> items, VideoPageRequest request, long totalItems) {

    public VideoPage {
        items = List.copyOf(items);
        Objects.requireNonNull(request, "page request is required");
        if (totalItems < 0) {
            throw new IllegalArgumentException("total items must not be negative");
        }
    }

    /** Pages needed to hold {@code totalItems} at this page size; 0 for an empty catalog. */
    public long totalPages() {
        return (totalItems + request.size() - 1) / request.size();
    }
}
