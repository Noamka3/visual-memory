package dev.visualmemory.video.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoStatus;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class VideoMapperTest {

    private static final Instant MICROS = Instant.parse("2026-01-01T12:00:00.123456Z");

    @Test
    void writesEveryColumnAsTheDatabaseExpects() {
        VideoId id = VideoId.newId();
        Video video = new Video(id, new VideoTitle("A video"), StorageKey.forVideo(id, VideoFormat.WEBM),
                VideoFormat.WEBM, 2048, 90_000L, VideoStatus.INDEXED, MICROS, null);

        VideoJpaEntity entity = VideoMapper.toEntity(video);

        assertThat(entity.id()).isEqualTo(id.value());
        assertThat(entity.title()).isEqualTo("A video");
        assertThat(entity.storageKey()).isEqualTo("videos/" + id.value() + ".webm");
        assertThat(entity.contentType()).isEqualTo("video/webm");
        assertThat(entity.sizeBytes()).isEqualTo(2048);
        assertThat(entity.durationMs()).isEqualTo(90_000L);
        assertThat(entity.status()).isEqualTo("INDEXED");
        assertThat(entity.createdAt()).isEqualTo(MICROS);
    }

    @ParameterizedTest
    @EnumSource(VideoStatus.class)
    void roundTripsEveryStatus(VideoStatus status) {
        Video video = videoWith(status, VideoFormat.MP4, MICROS);
        assertThat(VideoMapper.toDomain(VideoMapper.toEntity(video))).isEqualTo(video);
    }

    @ParameterizedTest
    @EnumSource(VideoFormat.class)
    void roundTripsEveryFormat(VideoFormat format) {
        Video video = videoWith(VideoStatus.UPLOADED, format, MICROS);
        assertThat(VideoMapper.toDomain(VideoMapper.toEntity(video))).isEqualTo(video);
    }

    @Test
    void roundTripsAnUnknownDuration() {
        Video video = Video.uploaded(VideoId.newId(), new VideoTitle("t"), VideoFormat.MP4, 1, MICROS);
        assertThat(VideoMapper.toDomain(VideoMapper.toEntity(video)).durationMs()).isNull();
    }

    @Test
    void truncatesTimestampsToMicrosecondsLikePostgres() {
        Instant withNanos = Instant.parse("2026-01-01T12:00:00.123456789Z");

        VideoJpaEntity entity = VideoMapper.toEntity(videoWith(VideoStatus.UPLOADED, VideoFormat.MP4, withNanos));

        assertThat(entity.createdAt()).isEqualTo(MICROS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"video/quicktime", "VIDEO/MP4", ""})
    void rejectsAStoredContentTypeThatIsNotASupportedFormat(String contentType) {
        VideoJpaEntity entity = entity(contentType, "UPLOADED");
        assertThatIllegalStateException().isThrownBy(() -> VideoMapper.toDomain(entity))
                .withMessage("stored content type is not a supported video format");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DELETED", "uploaded", ""})
    void rejectsAStoredStatusThatIsNotKnown(String status) {
        VideoJpaEntity entity = entity("video/mp4", status);
        assertThatIllegalStateException().isThrownBy(() -> VideoMapper.toDomain(entity))
                .withMessage("stored status is not a known video status");
    }

    @Test
    void readingARowThatBreaksADomainRuleFailsLoudly() {
        VideoId id = VideoId.newId();
        VideoJpaEntity blankTitle = new VideoJpaEntity(id.value(), "\u00A0", "videos/" + id.value() + ".mp4",
                "video/mp4", 1, null, "UPLOADED", MICROS, null);

        assertThatIllegalArgumentException().isThrownBy(() -> VideoMapper.toDomain(blankTitle));
    }

    private static VideoJpaEntity entity(String contentType, String status) {
        VideoId id = VideoId.newId();
        return new VideoJpaEntity(id.value(), "t", "videos/" + id.value() + ".mp4", contentType, 1, null, status,
                MICROS, null);
    }

    private static Video videoWith(VideoStatus status, VideoFormat format, Instant createdAt) {
        VideoId id = VideoId.newId();
        return new Video(id, new VideoTitle("t"), StorageKey.forVideo(id, format), format, 1, null, status, createdAt, null);
    }
}
