package dev.visualmemory.video.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoRepository;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class VideoPageRequestTest {

    @Test
    void theLimitsAreTheDocumentedOnes() {
        assertThat(VideoPageRequest.DEFAULT_PAGE).isZero();
        assertThat(VideoPageRequest.DEFAULT_SIZE).isEqualTo(20);
        assertThat(VideoPageRequest.MAX_SIZE).isEqualTo(VideoRepository.MAX_PAGE_SIZE).isEqualTo(100);
        assertThat(VideoPageRequest.MAX_OFFSET).isEqualTo(10_000);
    }

    @ParameterizedTest
    @CsvSource({
            "0, 1", "0, 20", "0, 100", "1, 100", "100, 100", "10000, 1", "500, 20", "5000, 2", "3333, 3", "125, 80"})
    void acceptsValuesWithinAllThreeLimits(int page, int size) {
        assertThat(VideoPageRequest.isWithinLimits(page, size)).isTrue();
        assertThat(new VideoPageRequest(page, size).offset()).isEqualTo(page * size);
    }

    @ParameterizedTest
    @CsvSource({
            "-1, 20", "0, 0", "0, -1", "0, 101",
            // one step past the offset limit, at several sizes
            "101, 100", "10001, 1", "501, 20", "5001, 2", "3334, 3",
            // an offset of exactly 10,001 (137 x 73): the first value past the limit
            "137, 73",
            "2147483647, 1", "2147483647, 100"})
    void rejectsValuesOutsideALimit(int page, int size) {
        assertThat(VideoPageRequest.isWithinLimits(page, size)).isFalse();
        assertThatThrownBy(() -> new VideoPageRequest(page, size)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aProductThatOverflowsALongIsStillRejected() {
        assertThat(VideoPageRequest.isWithinLimits(Long.MAX_VALUE, 2)).isFalse();
        assertThat(VideoPageRequest.isWithinLimits(Long.MAX_VALUE / 50, 100)).isFalse();
        assertThat(VideoPageRequest.isWithinLimits(Long.MIN_VALUE, 2)).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"0, 20, 0", "1, 20, 1", "20, 20, 1", "21, 20, 2", "100, 1, 100", "10150, 100, 102", "101, 100, 2"})
    void totalPagesCoversEveryItem(long totalItems, int size, long expectedPages) {
        VideoPage page = new VideoPage(List.of(), new VideoPageRequest(0, size), totalItems);

        assertThat(page.totalPages()).isEqualTo(expectedPages);
    }

    @Test
    void totalPagesCanExceedWhatPagingCanReach() {
        VideoPage page = new VideoPage(List.of(), new VideoPageRequest(100, 100), 1_000_000);

        assertThat(page.totalPages()).isEqualTo(10_000);
        assertThat(VideoPageRequest.isWithinLimits(page.totalPages() - 1, 100)).isFalse();
    }

    @Test
    void aPageKeepsItsOwnCopyOfTheItemsAndRejectsANegativeTotal() {
        List<Video> items = new ArrayList<>(List.of(video()));
        VideoPage page = new VideoPage(items, new VideoPageRequest(0, 20), 1);
        items.clear();

        assertThat(page.items()).hasSize(1);
        assertThatThrownBy(() -> page.items().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new VideoPage(List.of(), new VideoPageRequest(0, 20), -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Video video() {
        return Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 1, Instant.EPOCH);
    }
}
