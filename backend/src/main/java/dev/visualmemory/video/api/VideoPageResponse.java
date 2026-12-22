package dev.visualmemory.video.api;

import dev.visualmemory.video.application.VideoPage;
import java.util.List;

/**
 * One page of the catalog. {@code totalItems} and {@code totalPages} give the size of the whole
 * catalog; pages beyond the offset limit are counted but cannot be requested (ARCHITECTURE §11.6).
 */
public record VideoPageResponse(List<VideoSummaryResponse> items, int page, int size, long totalItems, long totalPages) {

    static VideoPageResponse from(VideoPage page) {
        return new VideoPageResponse(
                page.items().stream().map(VideoSummaryResponse::from).toList(),
                page.request().page(),
                page.request().size(),
                page.totalItems(),
                page.totalPages());
    }
}
