package dev.visualmemory.video.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VideoTest {

    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static final VideoTitle TITLE = new VideoTitle("A video");

    @Test
    void uploadedVideoStartsInAValidInitialState() {
        VideoId id = VideoId.newId();

        Video video = Video.uploaded(id, TITLE, VideoFormat.WEBM, 1024, NOW);

        assertThat(video.id()).isEqualTo(id);
        assertThat(video.title()).isEqualTo(TITLE);
        assertThat(video.format()).isEqualTo(VideoFormat.WEBM);
        assertThat(video.storageKey()).isEqualTo(StorageKey.forVideo(id, VideoFormat.WEBM));
        assertThat(video.sizeBytes()).isEqualTo(1024);
        assertThat(video.durationMs()).isNull();
        assertThat(video.status()).isEqualTo(VideoStatus.UPLOADED);
        assertThat(video.createdAt()).isEqualTo(NOW);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsANonPositiveSize(long size) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> Video.uploaded(VideoId.newId(), TITLE, VideoFormat.MP4, size, NOW))
                .withMessage("size must be positive");
    }

    @Test
    void acceptsTheLargestSize() {
        assertThat(Video.uploaded(VideoId.newId(), TITLE, VideoFormat.MP4, Long.MAX_VALUE, NOW).sizeBytes())
                .isEqualTo(Long.MAX_VALUE);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsANonPositiveDuration(long duration) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> videoWith(duration, VideoStatus.UPLOADED))
                .withMessage("duration must be positive when known");
    }

    @Test
    void acceptsAKnownPositiveDuration() {
        assertThat(videoWith(1L, VideoStatus.INDEXED).durationMs()).isEqualTo(1L);
    }

    @Test
    void rejectsAStorageKeyOfAnotherFormat() {
        VideoId id = VideoId.newId();
        StorageKey mp4Key = StorageKey.forVideo(id, VideoFormat.MP4);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Video(id, TITLE, mp4Key, VideoFormat.WEBM, 1, null, VideoStatus.UPLOADED, NOW, null))
                .withMessage("storage key does not belong to this video and format");
    }

    @Test
    void rejectsAStorageKeyOfAnotherVideo() {
        VideoId id = VideoId.newId();
        StorageKey otherVideosKey = StorageKey.forVideo(VideoId.newId(), VideoFormat.MP4);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Video(id, TITLE, otherVideosKey, VideoFormat.MP4, 1, null, VideoStatus.UPLOADED,
                        NOW, null))
                .withMessage("storage key does not belong to this video and format");
    }

    @Test
    void rejectsMissingRequiredValues() {
        VideoId id = VideoId.newId();
        StorageKey key = StorageKey.forVideo(id, VideoFormat.MP4);
        VideoStatus uploaded = VideoStatus.UPLOADED;
        VideoFormat mp4 = VideoFormat.MP4;

        assertThatNullPointerException().isThrownBy(() -> new Video(null, TITLE, key, mp4, 1, null, uploaded, NOW, null));
        assertThatNullPointerException().isThrownBy(() -> new Video(id, null, key, mp4, 1, null, uploaded, NOW, null));
        assertThatNullPointerException().isThrownBy(() -> new Video(id, TITLE, null, mp4, 1, null, uploaded, NOW, null));
        assertThatNullPointerException().isThrownBy(() -> new Video(id, TITLE, key, null, 1, null, uploaded, NOW, null));
        assertThatNullPointerException().isThrownBy(() -> new Video(id, TITLE, key, mp4, 1, null, null, NOW, null));
        assertThatNullPointerException().isThrownBy(() -> new Video(id, TITLE, key, mp4, 1, null, uploaded, null, null));
        assertThatNullPointerException().isThrownBy(() -> new VideoId(null));
    }

    @Test
    void transitionReturnsANewVideoAndLeavesTheOriginalUnchanged() {
        Video uploaded = Video.uploaded(VideoId.newId(), TITLE, VideoFormat.MP4, 10, NOW);

        Video processing = uploaded.transitionTo(VideoStatus.PROCESSING);

        assertThat(processing.status()).isEqualTo(VideoStatus.PROCESSING);
        assertThat(processing).usingRecursiveComparison().ignoringFields("status").isEqualTo(uploaded);
        assertThat(uploaded.status()).isEqualTo(VideoStatus.UPLOADED);
    }

    @Test
    void followsTheLifecycleToIndexed() {
        Video indexed = Video.uploaded(VideoId.newId(), TITLE, VideoFormat.MP4, 10, NOW)
                .transitionTo(VideoStatus.PROCESSING)
                .transitionTo(VideoStatus.INDEXED);

        assertThat(indexed.status()).isEqualTo(VideoStatus.INDEXED);
    }

    @Test
    void rejectsATransitionTheLifecycleDoesNotAllow() {
        Video uploaded = Video.uploaded(VideoId.newId(), TITLE, VideoFormat.MP4, 10, NOW);

        assertThatIllegalStateException().isThrownBy(() -> uploaded.transitionTo(VideoStatus.INDEXED))
                .withMessage("video cannot move from UPLOADED to INDEXED");
        assertThatNullPointerException().isThrownBy(() -> uploaded.transitionTo(null));
    }

    @Test
    void toStringNeverShowsTheTitle() {
        Video video = Video.uploaded(VideoId.newId(), TITLE, VideoFormat.MP4, 10, NOW);

        assertThat(video.toString()).doesNotContain(TITLE.value()).contains("title=VideoTitle[hidden]");
    }

    private static Video videoWith(Long duration, VideoStatus status) {
        VideoId id = VideoId.newId();
        StorageKey key = StorageKey.forVideo(id, VideoFormat.MP4);
        return new Video(id, TITLE, key, VideoFormat.MP4, 1, duration, status, NOW, null);
    }
}
