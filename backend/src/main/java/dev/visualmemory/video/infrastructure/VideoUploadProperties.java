package dev.visualmemory.video.infrastructure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Upload limits ({@code app.video-upload.*}).
 *
 * <p>{@code maxSize} is the largest accepted video file. Sizes use binary units: {@code 1GB} is
 * 1,073,741,824 bytes. The allowed range guards against typos and keeps the derived multipart
 * request limit far from overflow. This record's own error messages never echo the configured
 * value. A value that is not a size at all never reaches the record: Spring Boot rejects it while
 * binding, and its message quotes the value.
 */
@ConfigurationProperties("app.video-upload")
public record VideoUploadProperties(DataSize maxSize) {

    static final DataSize MIN_SIZE = DataSize.ofMegabytes(1);
    static final DataSize MAX_SIZE = DataSize.ofGigabytes(10);
    static final String SETTING = "VIDEO_MAX_UPLOAD_SIZE (app.video-upload.max-size)";

    public VideoUploadProperties {
        if (maxSize == null) {
            throw new IllegalStateException(SETTING + " is required.");
        }
        if (maxSize.compareTo(MIN_SIZE) < 0 || maxSize.compareTo(MAX_SIZE) > 0) {
            throw new IllegalStateException(SETTING + " must be between 1MB and 10GB.");
        }
    }
}
