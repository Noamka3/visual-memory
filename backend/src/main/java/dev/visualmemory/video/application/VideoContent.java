package dev.visualmemory.video.application;

import dev.visualmemory.video.domain.VideoFormat;
import java.util.Objects;
import org.springframework.core.io.Resource;

/**
 * A stored video file that was found and checked, ready to be sent.
 *
 * @param file      the stored file; its description and path are for the server only
 * @param format    the format recorded at upload, which gives the content type
 * @param sizeBytes the file's size, equal to the size recorded at upload
 */
public record VideoContent(Resource file, VideoFormat format, long sizeBytes) {

    public VideoContent {
        Objects.requireNonNull(file, "file is required");
        Objects.requireNonNull(format, "format is required");
        if (sizeBytes < 1) {
            throw new IllegalArgumentException("size must be at least 1 byte");
        }
    }
}
