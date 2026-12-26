package dev.visualmemory.video.infrastructure;

import dev.visualmemory.folder.domain.FolderId;
import dev.visualmemory.video.domain.StorageKey;
import dev.visualmemory.video.domain.Video;
import dev.visualmemory.video.domain.VideoFormat;
import dev.visualmemory.video.domain.VideoId;
import dev.visualmemory.video.domain.VideoStatus;
import dev.visualmemory.video.domain.VideoTitle;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;

/**
 * Converts between {@link Video} and {@link VideoJpaEntity}.
 *
 * <ul>
 *   <li>Enums are written by name and the format by its MIME type, exactly the text the
 *       database's CHECK constraints allow.</li>
 *   <li>Timestamps are truncated to microseconds, the precision of PostgreSQL's
 *       {@code timestamptz}, so what is stored is exactly what reads back. A {@link Video} whose
 *       timestamp has finer precision reads back truncated; services avoid this by taking
 *       {@code now} from a clock that ticks in microseconds.</li>
 *   <li>Reading goes through the domain constructors, so a row that breaks a domain rule fails
 *       loudly instead of producing an invalid {@link Video}. An unknown status or content type
 *       is reported as a data error ({@link IllegalStateException}).</li>
 * </ul>
 */
final class VideoMapper {

    private VideoMapper() {
    }

    static VideoJpaEntity toEntity(Video video) {
        return new VideoJpaEntity(
                video.id().value(),
                video.title().value(),
                video.storageKey().value(),
                video.format().mimeType(),
                video.sizeBytes(),
                video.durationMs(),
                video.status().name(),
                toDatabasePrecision(video.createdAt()),
                video.folderId() == null ? null : video.folderId().value());
    }

    static Video toDomain(VideoJpaEntity entity) {
        return new Video(
                new VideoId(entity.id()),
                new VideoTitle(entity.title()),
                new StorageKey(entity.storageKey()),
                formatOf(entity.contentType()),
                entity.sizeBytes(),
                entity.durationMs(),
                statusOf(entity.status()),
                entity.createdAt(),
                entity.folderId() == null ? null : new FolderId(entity.folderId()));
    }

    private static Instant toDatabasePrecision(Instant instant) {
        return instant.truncatedTo(ChronoUnit.MICROS);
    }

    private static VideoFormat formatOf(String contentType) {
        return Arrays.stream(VideoFormat.values())
                .filter(format -> format.mimeType().equals(contentType))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("stored content type is not a supported video format"));
    }

    private static VideoStatus statusOf(String status) {
        return Arrays.stream(VideoStatus.values())
                .filter(candidate -> candidate.name().equals(status))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("stored status is not a known video status"));
    }
}
